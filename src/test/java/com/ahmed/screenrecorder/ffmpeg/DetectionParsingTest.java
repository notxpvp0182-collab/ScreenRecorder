package com.ahmed.screenrecorder.ffmpeg;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Pure text-parsing tests: no FFmpeg needed. Fixtures are real FFmpeg 6.1 output. */
class DetectionParsingTest {

    private static final String ENCODERS = String.join("\n",
            "Encoders:",
            " V..... = Video",
            " A..... = Audio",
            " ..S... = Slice-level multithreading",
            " ------",
            " V....D a64multi             Multicolor charset for Commodore 64 (codec a64_multi)",
            " V....D libx264              libx264 H.264 / AVC / MPEG-4 AVC / MPEG-4 part 10 (codec h264)",
            " V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)",
            " A....D aac                  AAC (Advanced Audio Coding)",
            " S..... srt                  SubRip subtitle");

    @Test
    void encoderListIgnoresLegendAndReadsNames() {
        Set<String> names = EncoderDetector.parseEncoderList(ENCODERS);
        assertEquals(Set.of("a64multi", "libx264", "h264_nvenc", "aac", "srt"), names);
    }

    @Test
    void emptyOrGarbageEncoderListGivesNoEncoders() {
        assertTrue(EncoderDetector.parseEncoderList("").isEmpty());
        assertTrue(EncoderDetector.parseEncoderList("not ffmpeg output at all").isEmpty());
    }

    @Test
    void versionIsParsedFromBannerLine() {
        assertEquals("6.1.1-3ubuntu5", FFmpegManager.parseVersion(
                "ffmpeg version 6.1.1-3ubuntu5 Copyright (c) 2000-2023 the FFmpeg developers"));
        assertEquals("N-117000-gabcdef", FFmpegManager.parseVersion("ffmpeg version N-117000-gabcdef"));
    }

    @Test
    void hwaccelsAreParsedAfterHeader() {
        List<String> hw = FFmpegManager.parseHwaccels("Hardware acceleration methods:\nvdpau\ncuda\nvaapi\n\n");
        assertEquals(List.of("vdpau", "cuda", "vaapi"), hw);
        assertTrue(FFmpegManager.parseHwaccels("").isEmpty());
    }

    @Test
    void realCauseIsShownInsteadOfGenericLastLine() {
        String stderr = String.join("\n",
                "[h264_nvenc @ 0x5634b7d6c240] Cannot load libcuda.so.1",
                "[vost#0:0/h264_nvenc @ 0x5634b7d6be80] Error while opening encoder - maybe incorrect parameters such as bit_rate, rate, width or height.",
                "Error while filtering: Operation not permitted",
                "[out#0/null @ 0x5634b7d6a9c0] Nothing was written into output file, because at least one of its streams received no packets.");
        assertEquals("Cannot load libcuda.so.1", EncoderDetector.bestErrorLine(stderr, "h264_nvenc"));
    }

    @Test
    void emptyErrorOutputGivesExplicitMessage() {
        assertTrue(EncoderDetector.bestErrorLine("", "libx264").contains("no output"));
    }

    private static EncoderDetector.Result res(String name, String codec, EncoderDetector.Status st) {
        EncoderDetector.Spec spec = EncoderDetector.SPECS.stream()
                .filter(s -> s.name().equals(name)).findFirst().orElseThrow();
        assertEquals(codec, spec.codec());
        return new EncoderDetector.Result(spec, st, "");
    }

    @Test
    void recommendationPrefersWorkingHardwareThenSoftware() {
        var nvencBroken = res("h264_nvenc", "H.264", EncoderDetector.Status.LISTED_BUT_UNUSABLE);
        var x264 = res("libx264", "H.264", EncoderDetector.Status.AVAILABLE);
        assertEquals("libx264", EncoderDetector.recommend(List.of(nvencBroken, x264), "H.264").orElseThrow().spec().name());

        var nvencOk = res("h264_nvenc", "H.264", EncoderDetector.Status.AVAILABLE);
        assertEquals("h264_nvenc", EncoderDetector.recommend(List.of(nvencOk, x264), "H.264").orElseThrow().spec().name());

        Optional<EncoderDetector.Result> none = EncoderDetector.recommend(List.of(nvencBroken), "H.264");
        assertTrue(none.isEmpty(), "must not recommend an encoder that failed its test encode");
    }

    @Test
    void probeCommandIsARealEncodeToNullOutput() {
        var spec = EncoderDetector.SPECS.stream().filter(s -> s.name().equals("libaom-av1")).findFirst().orElseThrow();
        List<String> cmd = EncoderDetector.buildProbeCommand("ffmpeg", spec);
        assertTrue(cmd.containsAll(List.of("-c:v", "libaom-av1", "-cpu-used", "8", "-f", "null")));
        var aac = EncoderDetector.SPECS.stream().filter(s -> s.name().equals("aac")).findFirst().orElseThrow();
        assertTrue(EncoderDetector.buildProbeCommand("ffmpeg", aac).contains("-c:a"));
    }

    @Test
    void logSummaryFindsErrorsAndIgnoresNormalLines() {
        FFmpegLog log = new FFmpegLog("t", null, null);
        log.append("stderr", "Input #0, rawvideo, from 'pipe:0':");
        assertNull(log.errorSummary());
        log.append("stderr", "[vost#0:0 @ 0x1] Unknown encoder 'nope'");
        log.append("stderr", "Error opening output files: Encoder not found");
        String summary = log.errorSummary();
        assertNotNull(summary);
        assertTrue(summary.contains("Unknown encoder") && summary.contains("Encoder not found"));
    }
}
