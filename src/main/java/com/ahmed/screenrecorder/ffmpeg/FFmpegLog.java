package com.ahmed.screenrecorder.ffmpeg;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Keeps the stdout/stderr lines of one FFmpeg process: a bounded in-memory tail
 * (for readable error messages) plus an optional log file on disk.
 * Never stores command-line secrets: only what FFmpeg itself prints.
 */
public final class FFmpegLog {
    private static final int MAX_LINES = 400;
    private static final int MAX_LINE_LEN = 2000;

    private final String name;
    private final Deque<String> lines = new ArrayDeque<>();
    private final Consumer<String> sink;
    private BufferedWriter fileWriter;
    private final List<Thread> drainThreads = new ArrayList<>();

    public FFmpegLog(String name, Path logFileOrNull, Consumer<String> sinkOrNull) {
        this.name = name;
        this.sink = sinkOrNull;
        if (logFileOrNull != null) {
            try {
                Files.createDirectories(logFileOrNull.getParent());
                fileWriter = Files.newBufferedWriter(logFileOrNull, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                fileWriter.write("# " + name + " | " + LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
                fileWriter.newLine();
            } catch (IOException e) {
                fileWriter = null;
            }
        }
    }

    public synchronized void append(String stream, String line) {
        if (line == null) return;
        if (line.length() > MAX_LINE_LEN) line = line.substring(0, MAX_LINE_LEN) + "...";
        String full = "[" + stream + "] " + line;
        if (lines.size() >= MAX_LINES) lines.removeFirst();
        lines.addLast(full);
        if (fileWriter != null) {
            try {
                fileWriter.write(full);
                fileWriter.newLine();
            } catch (IOException e) {
                fileWriter = null;
            }
        }
    }

    /** Called when the process is over (or the log is no longer needed). */
    public synchronized void close() {
        if (fileWriter != null) {
            try { fileWriter.flush(); fileWriter.close(); } catch (IOException ignored) {}
            fileWriter = null;
        }
    }

    public synchronized void flush() {
        if (fileWriter != null) {
            try { fileWriter.flush(); } catch (IOException ignored) {}
        }
    }

    public synchronized List<String> tail(int n) {
        List<String> all = new ArrayList<>(lines);
        return all.subList(Math.max(0, all.size() - n), all.size());
    }

    /** The most recent lines that look like real errors, oldest first. */
    public synchronized List<String> lastErrorLines(int max) {
        List<String> found = new ArrayList<>();
        for (String l : lines) {
            if (looksLikeError(l)) found.add(l);
        }
        return found.subList(Math.max(0, found.size() - max), found.size());
    }

    /** One short human-readable sentence about what went wrong, or null if nothing looks wrong. */
    public synchronized String errorSummary() {
        List<String> errs = lastErrorLines(3);
        if (errs.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (String e : errs) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(e.replaceFirst("^\\[(stdout|stderr)] ", ""));
        }
        return sb.toString();
    }

    synchronized void registerDrain(Thread t) { drainThreads.add(t); }

    /** Waits until FFmpeg's output pipes are fully read, so the last error lines are not missed. */
    public void awaitDrain(long timeoutMs) {
        List<Thread> copy;
        synchronized (this) { copy = new ArrayList<>(drainThreads); }
        long deadline = System.currentTimeMillis() + timeoutMs;
        for (Thread t : copy) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            try { t.join(left); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    public String getName() { return name; }

    static boolean looksLikeError(String line) {
        String l = line.toLowerCase(Locale.ROOT);
        return l.contains("error") || l.contains("failed") || l.contains("invalid")
                || l.contains("cannot") || l.contains("could not") || l.contains("unknown encoder")
                || l.contains("not found") || l.contains("no such") || l.contains("unrecognized option")
                || l.contains("permission denied") || l.contains("conversion failed");
    }

    void forward(String message) {
        if (sink != null) sink.accept(message);
    }
}
