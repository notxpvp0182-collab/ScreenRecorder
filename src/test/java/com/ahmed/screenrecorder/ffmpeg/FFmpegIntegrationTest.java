package com.ahmed.screenrecorder.ffmpeg;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Runs the REAL ffmpeg binary. If ffmpeg is not installed the tests are skipped (not faked);
 * the CI workflow installs ffmpeg so they really run there.
 */
class FFmpegIntegrationTest {

    private static FFmpegManager.FFmpegInfo realInfo() {
        FFmpegManager.FFmpegInfo info = FFmpegManager.locate(List.of("ffmpeg"));
        assumeTrue(info.usable(), "ffmpeg is not installed on this machine, skipping");
        return info;
    }

    @Test
    void realFfmpegIsDetectedWithVersion() {
        FFmpegManager.FFmpegInfo info = realInfo();
        assertNotNull(info.version());
        assertFalse(info.version().isBlank());
        assertTrue(info.versionLine().toLowerCase().startsWith("ffmpeg version"));
    }

    @Test
    void fakeBinariesAreRejected() {
        FFmpegManager.FFmpegInfo info = FFmpegManager.locate(List.of("/nonexistent/path/ffmpeg"));
        assertFalse(info.usable());
        assertNotNull(info.problem());
        assertFalse(FFmpegManager.locate(List.of()).usable());
    }

    @Test
    void everyAvailableEncoderPassedARealTestEncode() {
        FFmpegManager.FFmpegInfo info = realInfo();
        EncoderDetector.Report report = EncoderDetector.detect(info, null, null);
        // Every encoder marked AVAILABLE must have really encoded; every other one must say why not.
        for (EncoderDetector.Result r : report.results()) {
            if (r.status() == EncoderDetector.Status.LISTED_BUT_UNUSABLE) {
                assertFalse(r.detail().isBlank(), r.spec().name() + " is unusable but gave no reason");
            }
        }
        // PCM is built into every FFmpeg, so it must pass; this proves the probe works end to end.
        assertTrue(report.isAvailable("pcm_s16le"), report.toReadableText());
        assertNotNull(report.ffmpegVersion());
    }

    @Test
    void failingProcessOutputIsCapturedAsReadableError() throws Exception {
        FFmpegManager.FFmpegInfo info = realInfo();
        FFmpegLog log = new FFmpegLog("bad-encoder", null, null);
        Process p = FFmpegManager.startLogged(List.of(info.path(), "-hide_banner", "-f", "lavfi",
                "-i", "color=c=black:s=64x64:d=0.1", "-c:v", "no_such_encoder_xyz", "-f", "null", "-"), log);
        assertTrue(p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
        log.awaitDrain(2000);
        assertNotEquals(0, p.exitValue());
        String summary = log.errorSummary();
        assertNotNull(summary, "FFmpeg failed but no error text was captured");
        assertTrue(summary.toLowerCase().contains("encoder"), summary);
    }
}
