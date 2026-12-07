package com.ahmed.screenrecorder.ffmpeg;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/**
 * Detects which encoders FFmpeg can REALLY use.
 * Step 1: read "ffmpeg -encoders" (what the build contains).
 * Step 2: run a tiny real test encode per encoder (hardware encoders also need a GPU + driver).
 * An encoder is only AVAILABLE if step 2 succeeded.
 */
public final class EncoderDetector {

    public enum Kind { VIDEO, AUDIO }
    public enum Status {
        /** Test encode succeeded: safe to offer to the user. */
        AVAILABLE,
        /** FFmpeg was built with it, but the test encode failed (no GPU/driver/etc.). */
        LISTED_BUT_UNUSABLE,
        /** This FFmpeg build does not contain it. */
        NOT_IN_BUILD
    }

    public record Spec(String name, String codec, String family, Kind kind) {}
    public record Result(Spec spec, Status status, String detail) {}

    public record Report(String ffmpegVersion, String ffmpegPath, String os, String arch,
                         List<Result> results, Result recommendedH264, String generatedAt) {

        public List<Result> available(Kind kind) {
            List<Result> out = new ArrayList<>();
            for (Result r : results) {
                if (r.status() == Status.AVAILABLE && r.spec().kind() == kind) out.add(r);
            }
            return out;
        }

        public boolean isAvailable(String encoderName) {
            for (Result r : results) {
                if (r.spec().name().equals(encoderName)) return r.status() == Status.AVAILABLE;
            }
            return false;
        }

        public String toReadableText() {
            StringBuilder sb = new StringBuilder();
            sb.append("=== OBS encoder detection ===\n");
            sb.append("time: ").append(generatedAt).append('\n');
            sb.append("os: ").append(os).append(" / ").append(arch).append('\n');
            sb.append("ffmpeg: ").append(ffmpegVersion).append(" (").append(ffmpegPath).append(")\n");
            for (Result r : results) {
                sb.append(String.format(Locale.ROOT, "%-20s %-20s %s%s%n", r.spec().name(), r.status(),
                        r.spec().family(), r.detail() == null || r.detail().isEmpty() ? "" : "  -> " + r.detail()));
            }
            sb.append("recommended H.264 encoder: ")
              .append(recommendedH264 == null ? "NONE (no usable H.264 encoder)" : recommendedH264.spec().name()).append('\n');
            return sb.toString();
        }
    }

    // Order matters inside a codec family: this is also the recommendation order (hardware first).
    static final List<Spec> SPECS = List.of(
            new Spec("h264_nvenc", "H.264", "NVIDIA NVENC", Kind.VIDEO),
            new Spec("hevc_nvenc", "H.265", "NVIDIA NVENC", Kind.VIDEO),
            new Spec("av1_nvenc", "AV1", "NVIDIA NVENC", Kind.VIDEO),
            new Spec("h264_amf", "H.264", "AMD AMF", Kind.VIDEO),
            new Spec("hevc_amf", "H.265", "AMD AMF", Kind.VIDEO),
            new Spec("av1_amf", "AV1", "AMD AMF", Kind.VIDEO),
            new Spec("h264_qsv", "H.264", "Intel Quick Sync", Kind.VIDEO),
            new Spec("hevc_qsv", "H.265", "Intel Quick Sync", Kind.VIDEO),
            new Spec("av1_qsv", "AV1", "Intel Quick Sync", Kind.VIDEO),
            new Spec("h264_videotoolbox", "H.264", "Apple VideoToolbox", Kind.VIDEO),
            new Spec("hevc_videotoolbox", "H.265", "Apple VideoToolbox", Kind.VIDEO),
            new Spec("h264_mediacodec", "H.264", "Android MediaCodec", Kind.VIDEO),
            new Spec("hevc_mediacodec", "H.265", "Android MediaCodec", Kind.VIDEO),
            new Spec("libx264", "H.264", "Software (x264)", Kind.VIDEO),
            new Spec("libx265", "H.265", "Software (x265)", Kind.VIDEO),
            new Spec("libsvtav1", "AV1", "Software (SVT-AV1)", Kind.VIDEO),
            new Spec("libaom-av1", "AV1", "Software (libaom)", Kind.VIDEO),
            new Spec("libvpx-vp9", "VP9", "Software (libvpx)", Kind.VIDEO),
            new Spec("aac", "AAC", "Native AAC", Kind.AUDIO),
            new Spec("libopus", "Opus", "libopus", Kind.AUDIO),
            new Spec("flac", "FLAC", "Native FLAC", Kind.AUDIO),
            new Spec("pcm_s16le", "PCM", "PCM 16-bit", Kind.AUDIO));

    private EncoderDetector() {}

    public static Report detect(FFmpegManager.FFmpegInfo info, Path logDir, Consumer<String> sink) {
        String bin = info.path();
        FFmpegManager.ProcessResult listing = FFmpegManager.run(List.of(bin, "-hide_banner", "-encoders"), 15000);
        Set<String> inBuild = listing.success() ? parseEncoderList(listing.stdout()) : Set.of();
        boolean listFailed = !listing.success();

        Map<Spec, Future<Result>> futures = new LinkedHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "OBS-EncoderProbe");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        try {
            for (Spec spec : SPECS) {
                futures.put(spec, pool.submit(() -> probeOne(bin, spec, inBuild, listFailed, listing)));
            }
            List<Result> results = new ArrayList<>();
            for (Map.Entry<Spec, Future<Result>> e : futures.entrySet()) {
                try {
                    results.add(e.getValue().get());
                } catch (Exception ex) {
                    results.add(new Result(e.getKey(), Status.LISTED_BUT_UNUSABLE, "probe crashed: " + ex.getMessage()));
                }
            }
            Result rec = recommend(results, "H.264").orElse(null);
            Report report = new Report(info.version(), bin, System.getProperty("os.name", "unknown"),
                    System.getProperty("os.arch", "unknown"), results, rec,
                    LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
            writeReportFile(report, logDir);
            return report;
        } finally {
            pool.shutdownNow();
        }
    }

    private static Result probeOne(String bin, Spec spec, Set<String> inBuild, boolean listFailed,
                                   FFmpegManager.ProcessResult listing) {
        if (listFailed) {
            return new Result(spec, Status.LISTED_BUT_UNUSABLE,
                    "could not read encoder list: " + (listing.startError() != null ? listing.startError()
                            : "exit " + listing.exitCode()));
        }
        if (!inBuild.contains(spec.name())) {
            return new Result(spec, Status.NOT_IN_BUILD, "");
        }
        FFmpegManager.ProcessResult r = FFmpegManager.run(buildProbeCommand(bin, spec), timeoutFor(spec));
        if (r.success()) return new Result(spec, Status.AVAILABLE, "");
        if (r.timedOut()) return new Result(spec, Status.LISTED_BUT_UNUSABLE, "test encode timed out");
        return new Result(spec, Status.LISTED_BUT_UNUSABLE,
                bestErrorLine(r.stderr().isBlank() ? r.stdout() : r.stderr(), spec.name()));
    }

    // A real encode of a few synthetic frames (hardware encoders reject this if no GPU/driver).
    static List<String> buildProbeCommand(String bin, Spec spec) {
        List<String> c = new ArrayList<>(List.of(bin, "-hide_banner", "-loglevel", "error", "-nostdin"));
        if (spec.kind() == Kind.AUDIO) {
            c.addAll(List.of("-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo", "-t", "0.3", "-c:a", spec.name()));
        } else {
            // 640x368: multiple of 16 and above the minimum frame size of NVENC/AMF/QSV encoders
            c.addAll(List.of("-f", "lavfi", "-i", "color=c=black:s=640x368:r=30", "-frames:v", "5", "-c:v", spec.name()));
            if (spec.name().equals("libaom-av1")) c.addAll(List.of("-cpu-used", "8"));
            if (spec.name().equals("libsvtav1")) c.addAll(List.of("-preset", "12"));
            if (spec.name().equals("libvpx-vp9")) c.addAll(List.of("-deadline", "realtime", "-cpu-used", "8"));
        }
        c.addAll(List.of("-f", "null", "-"));
        return c;
    }

    private static long timeoutFor(Spec spec) {
        return spec.family().startsWith("Software") ? 30000 : 12000;
    }

    /** Best AVAILABLE encoder of a codec family: hardware first (list order), then software. */
    public static Optional<Result> recommend(List<Result> results, String codec) {
        for (Result r : results) {
            if (r.spec().kind() == Kind.VIDEO && r.spec().codec().equals(codec) && r.status() == Status.AVAILABLE) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }

    // ---------- parsing ----------

    /** Parses "ffmpeg -encoders" output. Lines look like: " V....D libx264   libx264 H.264 / AVC ...". */
    static Set<String> parseEncoderList(String stdout) {
        Set<String> names = new HashSet<>();
        boolean body = false;
        for (String raw : stdout.split("\\R")) {
            String line = raw.trim();
            if (!body) {
                if (line.startsWith("------")) body = true;
                continue;
            }
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s+");
            if (parts.length >= 2 && parts[0].length() == 6 && "VAS".indexOf(parts[0].charAt(0)) >= 0) {
                names.add(parts[1]);
            }
        }
        return names;
    }

    /**
     * Picks the line that explains WHY an encoder failed. FFmpeg prints the real cause first
     * (e.g. "[h264_nvenc @ 0x..] Cannot load libcuda.so.1") and generic noise last, so we prefer
     * the encoder's own message and skip the generic lines.
     */
    static String bestErrorLine(String text, String encoderName) {
        String firstOwn = null;
        String firstUseful = null;
        for (String raw : text.split("\\R")) {
            String l = raw.trim();
            if (l.isEmpty() || isGenericNoise(l)) continue;
            if (firstUseful == null) firstUseful = l;
            if (firstOwn == null && l.startsWith("[" + encoderName + " @")) firstOwn = l;
        }
        String best = firstOwn != null ? firstOwn : (firstUseful != null ? firstUseful : "unknown error (no output from FFmpeg)");
        best = best.replaceFirst("^\\[[^\\]]*@ 0x[0-9a-fA-F]+] ?", "");
        return best.length() > 200 ? best.substring(0, 200) + "..." : best;
    }

    private static boolean isGenericNoise(String l) {
        return l.contains("Nothing was written into output file")
                || l.contains("Error while opening encoder - maybe incorrect parameters")
                || l.startsWith("Error while filtering");
    }

    private static void writeReportFile(Report report, Path logDir) {
        if (logDir == null) return;
        try {
            java.nio.file.Files.createDirectories(logDir);
            java.nio.file.Files.writeString(logDir.resolve("encoder-detection.txt"), report.toReadableText());
        } catch (Exception ignored) {}
    }
}
