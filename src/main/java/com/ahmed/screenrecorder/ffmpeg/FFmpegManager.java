package com.ahmed.screenrecorder.ffmpeg;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Finds a working FFmpeg binary and reports what it really is (version, build flags, hwaccels).
 * Pure Java (no Minecraft/Fabric classes) so it can be unit-tested anywhere.
 */
public final class FFmpegManager {
    private static final FFmpegManager INSTANCE = new FFmpegManager();
    private static final int MAX_CAPTURE_CHARS = 1_000_000;

    /** Result of running an external process with stdout and stderr captured separately. */
    public record ProcessResult(int exitCode, String stdout, String stderr, boolean timedOut, String startError) {
        public boolean started() { return startError == null; }
        public boolean success() { return started() && !timedOut && exitCode == 0; }
    }

    /** What we know about the FFmpeg we found (or why none was found). */
    public record FFmpegInfo(boolean usable, String path, String version, String versionLine,
                             String buildConfiguration, List<String> hwaccels, String problem) {
        public static FFmpegInfo unusable(String problem) {
            return new FFmpegInfo(false, null, null, null, null, List.of(), problem);
        }
    }

    private volatile FFmpegInfo info = FFmpegInfo.unusable("FFmpeg detection has not run yet");
    private volatile EncoderDetector.Report encoderReport;
    private volatile Path logDir;
    private volatile Consumer<String> logSink;
    private volatile boolean detecting;

    public static FFmpegManager getInstance() { return INSTANCE; }

    public void configureLogging(Path directory, Consumer<String> sink) {
        this.logDir = directory;
        this.logSink = sink;
    }

    public Path getLogDir() { return logDir; }
    public Consumer<String> getLogSink() { return logSink; }

    public FFmpegInfo getInfo() { return info; }
    public EncoderDetector.Report getEncoderReport() { return encoderReport; }
    public boolean isDetecting() { return detecting; }

    /** Path of the FFmpeg that passed real detection, or null. */
    public String getBinaryPath() {
        FFmpegInfo i = info;
        return i.usable() ? i.path() : null;
    }

    /** True only when a real FFmpeg binary was run and answered correctly. */
    public boolean isAvailable() { return info.usable(); }

    /**
     * Runs full detection on a background thread: binary -> version -> hwaccels -> encoders.
     * Candidates are tried in order; the first one that really runs wins.
     */
    public void detectAsync(List<String> candidates) {
        Thread t = new Thread(() -> detectBlocking(candidates), "OBS-FFmpeg-Detect");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    public synchronized void detectBlocking(List<String> candidates) {
        detecting = true;
        try {
            FFmpegInfo found = locate(candidates);
            this.info = found;
            if (found.usable()) {
                log("FFmpeg " + found.version() + " at " + found.path());
                this.encoderReport = EncoderDetector.detect(found, logDir, logSink);
                log(encoderReport.toReadableText());
            } else {
                this.encoderReport = null;
                log("FFmpeg NOT available: " + found.problem());
            }
        } finally {
            detecting = false;
        }
    }

    /** Called when no FFmpeg could be found or downloaded, so the UI and logs show a real reason. */
    public void reportNotFound(String reason) {
        this.info = FFmpegInfo.unusable(reason);
        this.encoderReport = null;
        log("FFmpeg NOT available: " + reason);
    }

    /** Tries each candidate by actually executing it. Never assumes anything exists. */
    public static FFmpegInfo locate(List<String> candidates) {
        Set<String> unique = new LinkedHashSet<>();
        for (String c : candidates) {
            if (c != null && !c.isBlank()) unique.add(c.trim());
        }
        if (unique.isEmpty()) return FFmpegInfo.unusable("No FFmpeg candidate paths to try");

        List<String> failures = new ArrayList<>();
        for (String candidate : unique) {
            ProcessResult r = run(List.of(candidate, "-hide_banner", "-version"), 8000);
            if (!r.started()) {
                failures.add(candidate + ": cannot start (" + r.startError() + ")");
                continue;
            }
            if (r.timedOut()) {
                failures.add(candidate + ": timed out while reading version");
                continue;
            }
            if (r.exitCode() != 0) {
                failures.add(candidate + ": exited with code " + r.exitCode());
                continue;
            }
            String versionLine = firstLineStartingWith(r.stdout(), "ffmpeg version");
            if (versionLine == null) {
                failures.add(candidate + ": output does not look like FFmpeg");
                continue;
            }
            String version = parseVersion(versionLine);
            String config = firstLineStartingWith(r.stdout(), "configuration:");
            List<String> hw = List.of();
            ProcessResult hwr = run(List.of(candidate, "-hide_banner", "-hwaccels"), 8000);
            if (hwr.success()) hw = parseHwaccels(hwr.stdout());
            return new FFmpegInfo(true, candidate, version, versionLine,
                    config == null ? "" : config.substring("configuration:".length()).trim(), hw, null);
        }
        return FFmpegInfo.unusable(String.join("; ", failures));
    }

    // ---------- parsing (static + package-private so tests can feed fixed text) ----------

    static String parseVersion(String versionLine) {
        String rest = versionLine.substring("ffmpeg version".length()).trim();
        int sp = rest.indexOf(' ');
        return sp > 0 ? rest.substring(0, sp) : rest;
    }

    static List<String> parseHwaccels(String stdout) {
        List<String> out = new ArrayList<>();
        boolean inList = false;
        for (String raw : stdout.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.toLowerCase().startsWith("hardware acceleration methods")) { inList = true; continue; }
            if (inList) out.add(line);
        }
        return out;
    }

    private static String firstLineStartingWith(String text, String prefix) {
        for (String raw : text.split("\\R")) {
            String line = raw.trim();
            if (line.toLowerCase().startsWith(prefix)) return line;
        }
        return null;
    }

    // ---------- process helper ----------

    /**
     * Runs a command and captures stdout and stderr on separate threads
     * (so a full pipe can never deadlock), with a hard timeout.
     */
    public static ProcessResult run(List<String> command, long timeoutMs) {
        Process p;
        try {
            p = new ProcessBuilder(command).start();
        } catch (IOException | RuntimeException e) {
            return new ProcessResult(-1, "", "", false, String.valueOf(e.getMessage()));
        }
        try { p.getOutputStream().close(); } catch (IOException ignored) {}

        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        Thread tOut = pump(p, true, out);
        Thread tErr = pump(p, false, err);
        boolean finished;
        try {
            finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            return new ProcessResult(-1, "", "", true, null);
        }
        if (!finished) {
            p.destroyForcibly();
            try { p.waitFor(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        try { tOut.join(1000); tErr.join(1000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        synchronized (out) { synchronized (err) {
            return new ProcessResult(finished ? p.exitValue() : -1, out.toString(), err.toString(), !finished, null);
        } }
    }

    private static Thread pump(Process p, boolean stdout, StringBuilder target) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    stdout ? p.getInputStream() : p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (target) {
                        if (target.length() < MAX_CAPTURE_CHARS) target.append(line).append('\n');
                    }
                }
            } catch (IOException ignored) {}
        }, stdout ? "OBS-proc-out" : "OBS-proc-err");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * Starts a long-running FFmpeg process whose stdout and stderr are both drained into an FFmpegLog.
     * Caller owns the returned process (write frames to its stdin, then close it).
     */
    public static Process startLogged(List<String> command, FFmpegLog log) throws IOException {
        log.append("cmd", String.join(" ", command));
        ProcessBuilder pb = new ProcessBuilder(command);
        Process p = pb.start();
        drainInto(p, true, log);
        drainInto(p, false, log);
        return p;
    }

    private static void drainInto(Process p, boolean stdout, FFmpegLog log) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    stdout ? p.getInputStream() : p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) log.append(stdout ? "stdout" : "stderr", line);
            } catch (IOException ignored) {}
        }, stdout ? "OBS-FFmpeg-out" : "OBS-FFmpeg-err");
        t.setDaemon(true);
        log.registerDrain(t);
        t.start();
    }

    private void log(String message) {
        Consumer<String> s = logSink;
        if (s != null) s.accept(message);
    }
}
