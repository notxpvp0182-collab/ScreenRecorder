package com.ahmed.screenrecorder.capture;

import com.ahmed.screenrecorder.ScreenRecorderClient;
import com.ahmed.screenrecorder.audio.WavAudioTrackRecorder;
import com.ahmed.screenrecorder.config.RecordingConfig;
import com.ahmed.screenrecorder.ffmpeg.FFmpegLog;
import com.ahmed.screenrecorder.ffmpeg.FFmpegManager;

import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * High-Compatibility Universal MP4 Video Encoder.
 * Ensures every saved .mp4 uses 16-pixel macroblock alignment and standard MP4 headers
 * so Android File Manager and PC players play it smoothly without errors.
 */
public class FFmpegEncoder {
    public static final int SMOOTH_STREAM_FPS = 15;
    private Process ffmpegProcess;
    private OutputStream ffmpegStdin;
    private File finalOutputFile;
    private File tempVideoFile;
    private String nativeFFmpegBin;
    private boolean usingNativeFFmpeg = false;

    private FFmpegLog ffmpegLog;
    private volatile String lastError;
    private NativeMjpegMp4Muxer fallbackMp4Muxer;
    private int targetW = 640;
    private int targetH = 368;

    private final OutputStream silentPipe = new OutputStream() {
        @Override
        public void write(int b) {}
        @Override
        public void write(byte[] b, int off, int len) {}
    };

    /** True only if a real FFmpeg binary was executed and answered correctly. */
    public static boolean isFFmpegAvailable() {
        return FFmpegManager.getInstance().isAvailable();
    }

    /** Short readable reason of the last FFmpeg problem, or null if everything is fine. */
    public String getLastError() {
        return lastError;
    }

    public void start(File outputFile, int sourceWidth, int sourceHeight) throws IOException {
        this.finalOutputFile = outputFile;
        RecordingConfig cfg = RecordingConfig.get();

        String detected = FFmpegManager.getInstance().getBinaryPath();
        this.nativeFFmpegBin = detected != null ? detected : NativeFFmpegExtractor.getReadyFFmpegPathInstantly();

        // Macroblock-aligned resolution (multiples of 16) so hardware decoders never show "Can't play video"
        int desiredW = (this.nativeFFmpegBin != null) ? Math.min(1280, cfg.getTargetWidth()) : 640;
        this.targetW = Math.max(320, (desiredW / 16) * 16);
        int rawH = (sourceWidth > 0 && sourceHeight > 0) ? ((this.targetW * sourceHeight) / sourceWidth) : 360;
        this.targetH = Math.max(192, (rawH / 16) * 16);

        if (this.nativeFFmpegBin != null) {
            try {
                this.tempVideoFile = new File(outputFile.getParentFile(), "temp_" + outputFile.getName());
                List<String> cmd = new ArrayList<>();
                cmd.add(this.nativeFFmpegBin);
                cmd.add("-y");
                cmd.add("-hide_banner");
                cmd.add("-loglevel");
                cmd.add("warning");
                cmd.add("-nostats");
                cmd.add("-f");
                cmd.add("rawvideo");
                cmd.add("-pix_fmt");
                cmd.add("rgb24");
                cmd.add("-s");
                cmd.add(targetW + "x" + targetH);
                cmd.add("-r");
                cmd.add(String.valueOf(SMOOTH_STREAM_FPS));
                cmd.add("-i");
                cmd.add("pipe:0");
                cmd.add("-c:v");
                cmd.add("libx264");
                cmd.add("-preset");
                cmd.add("ultrafast");
                cmd.add("-profile:v");
                cmd.add("baseline");
                cmd.add("-level");
                cmd.add("3.1");
                cmd.add("-crf");
                cmd.add(String.valueOf(cfg.videoQuality.crf));
                cmd.add("-pix_fmt");
                cmd.add("yuv420p");
                cmd.add("-movflags");
                cmd.add("+faststart");
                cmd.add(this.tempVideoFile.getAbsolutePath());

                java.nio.file.Path logDir = FFmpegManager.getInstance().getLogDir();
                this.ffmpegLog = new FFmpegLog("recording " + outputFile.getName(),
                        logDir == null ? null : logDir.resolve("ffmpeg-recording.log"),
                        FFmpegManager.getInstance().getLogSink());
                this.ffmpegProcess = FFmpegManager.startLogged(cmd, ffmpegLog);
                this.ffmpegStdin = new BufferedOutputStream(ffmpegProcess.getOutputStream(), 512 * 1024);

                this.usingNativeFFmpeg = true;
                ScreenRecorderClient.LOGGER.info("Started Native FFmpeg H.264 Baseline MP4 Encoder ({}x{} @ {} FPS)",
                        targetW, targetH, SMOOTH_STREAM_FPS);
                return;
            } catch (Exception e) {
                this.lastError = "FFmpeg could not be started: " + e.getMessage();
                ScreenRecorderClient.LOGGER.warn("Native FFmpeg launch fallback: {}", e.getMessage());
            }
        }

        this.usingNativeFFmpeg = false;
        this.fallbackMp4Muxer = new NativeMjpegMp4Muxer(outputFile, targetW, targetH, SMOOTH_STREAM_FPS);
        ScreenRecorderClient.LOGGER.info("Started Standard ISO MP4 H.264 Encoder ({}x{} @ {} FPS)",
                targetW, targetH, SMOOTH_STREAM_FPS);
    }

    public boolean isUsingNativeFFmpeg() { return usingNativeFFmpeg; }

    public int getTargetW() { return targetW; }
    public int getTargetH() { return targetH; }

    public synchronized void writePacedFrames(byte[] rgbBytes, int count) throws IOException {
        if (count <= 0) return;
        if (usingNativeFFmpeg && ffmpegStdin != null && ffmpegProcess != null) {
            if (!ffmpegProcess.isAlive()) {
                throw new IOException(describeProcessDeath());
            }
            try {
                for (int i = 0; i < count; i++) {
                    ffmpegStdin.write(rgbBytes);
                }
            } catch (IOException e) {
                // Broken pipe means FFmpeg died: show FFmpeg's own explanation, not just "Broken pipe".
                throw new IOException(describeProcessDeath(), e);
            }
        } else if (fallbackMp4Muxer != null) {
            fallbackMp4Muxer.loadRgbAndEncode(rgbBytes, count);
        }
    }

    private String describeProcessDeath() {
        if (ffmpegLog != null) ffmpegLog.awaitDrain(800);
        String reason = ffmpegLog != null ? ffmpegLog.errorSummary() : null;
        String exit = "";
        try {
            if (ffmpegProcess != null && !ffmpegProcess.isAlive()) exit = " (exit code " + ffmpegProcess.exitValue() + ")";
        } catch (IllegalThreadStateException ignored) {}
        String msg = "FFmpeg stopped unexpectedly" + exit + (reason != null ? ": " + reason : ". See logs/obs/ffmpeg-recording.log");
        this.lastError = msg;
        return msg;
    }

    public OutputStream getAudioOutputStream() {
        return silentPipe;
    }

    public synchronized void stopAndFinalize() {
        if (usingNativeFFmpeg) {
            try {
                if (ffmpegStdin != null) {
                    ffmpegStdin.flush();
                    ffmpegStdin.close();
                    ffmpegStdin = null;
                }
                if (ffmpegProcess != null) {
                    if (!ffmpegProcess.waitFor(30, TimeUnit.SECONDS)) {
                        ffmpegProcess.destroyForcibly();
                        this.lastError = "FFmpeg did not finish within 30 s and was stopped";
                    } else if (ffmpegProcess.exitValue() != 0) {
                        if (ffmpegLog != null) ffmpegLog.awaitDrain(1500);
                        String reason = ffmpegLog != null ? ffmpegLog.errorSummary() : null;
                        this.lastError = "FFmpeg exited with code " + ffmpegProcess.exitValue()
                                + (reason != null ? ": " + reason : "");
                    }
                    ffmpegProcess = null;
                }

                File wavFile = WavAudioTrackRecorder.getCompanionWavFile(finalOutputFile);
                if (tempVideoFile != null && tempVideoFile.exists() && tempVideoFile.length() > 512) {
                    if (wavFile.exists() && wavFile.length() > 100 && nativeFFmpegBin != null) {
                        FFmpegManager.ProcessResult mux = FFmpegManager.run(java.util.List.of(
                                nativeFFmpegBin, "-y", "-hide_banner", "-loglevel", "warning",
                                "-i", tempVideoFile.getAbsolutePath(),
                                "-i", wavFile.getAbsolutePath(),
                                "-c:v", "copy",
                                "-c:a", "aac", "-b:a", "160k",
                                "-shortest", "-movflags", "+faststart",
                                finalOutputFile.getAbsolutePath()), 120_000);
                        if (!mux.success() || !finalOutputFile.exists() || finalOutputFile.length() < 512) {
                            String why = mux.startError() != null ? mux.startError()
                                    : mux.timedOut() ? "timed out after 120 s"
                                    : "exit code " + mux.exitCode() + " " + FFmpegEncoder.lastLine(mux.stderr());
                            this.lastError = "Audio mux failed, saved video without audio: " + why;
                            ScreenRecorderClient.LOGGER.error(this.lastError);
                            if (finalOutputFile.exists()) finalOutputFile.delete();
                            tempVideoFile.renameTo(finalOutputFile);
                        } else {
                            tempVideoFile.delete();
                        }
                    } else {
                        if (finalOutputFile.exists()) finalOutputFile.delete();
                        tempVideoFile.renameTo(finalOutputFile);
                    }
                }
                if (wavFile.exists()) wavFile.delete();
            } catch (Exception e) {
                ScreenRecorderClient.LOGGER.error("Error finalizing native FFmpeg MP4", e);
            } finally {
                if (ffmpegLog != null) {
                    ffmpegLog.awaitDrain(1000);
                    ffmpegLog.close();
                }
            }
        } else if (fallbackMp4Muxer != null) {
            try {
                fallbackMp4Muxer.finishCleanly();
                File wavFile = WavAudioTrackRecorder.getCompanionWavFile(finalOutputFile);
                if (wavFile.exists()) wavFile.delete();
            } catch (Exception e) {
                ScreenRecorderClient.LOGGER.error("Error finalizing ISO MP4", e);
            }
            fallbackMp4Muxer = null;
        }
    }

    private static String lastLine(String text) {
        String last = "";
        for (String l : text.split("\\R")) {
            if (!l.isBlank()) last = l.trim();
        }
        return last;
    }
}
