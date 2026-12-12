package dev.redbeastsam.vibesindev.audio;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.util.ProcessRunner;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class FFmpegManager {
  private static final Pattern MEAN_VOLUME_PATTERN =
      Pattern.compile("mean_volume:\\s*([-+]?\\d+(?:\\.\\d+)?)\\s*dB", Pattern.CASE_INSENSITIVE);
  private final VibesInDevPlugin plugin;
  private final String executable;
  private final Duration timeout;
  private final java.util.concurrent.ExecutorService ffmpegExecutor;

  public FFmpegManager(VibesInDevPlugin plugin) {
    this.plugin = plugin;
    this.executable = plugin.getConfig().getString("tools.ffmpeg", "ffmpeg");
    this.timeout =
        Duration.ofSeconds(plugin.getConfig().getLong("tools.process-timeout-seconds", 300));
    int maxFfmpeg = plugin.getConfig().getInt("limits.max-concurrent-ffmpeg", 2);
    this.ffmpegExecutor = java.util.concurrent.Executors.newFixedThreadPool(maxFfmpeg);
  }

  public void shutdown() {
    ffmpegExecutor.shutdownNow();
  }

  public CompletableFuture<Path> convert(Path input, Path outputDirectory) {
    return ProcessRunner.supplyCancellable(
        ffmpegExecutor,
        () -> {
          Path tempOutput = null;
          try {
            Files.createDirectories(outputDirectory);

            String fileName = input.getFileName().toString();
            int dot = fileName.lastIndexOf('.');
            String id = dot > 0 ? fileName.substring(0, dot) : fileName;

            Path output = outputDirectory.resolve(id + ".ogg");
            tempOutput = outputDirectory.resolve(id + ".ogg.tmp");

            int sampleRate = plugin.getConfig().getInt("audio.sample-rate", 48000);
            int channels = plugin.getConfig().getInt("audio.channels", 2);
            int quality = plugin.getConfig().getInt("audio.vorbis-quality", 5);

            List<String> command =
                List.of(
                    executable,
                    "-y",
                    "-nostdin",
                    "-hide_banner",
                    "-loglevel",
                    "error",
                    "-i",
                    input.toString(),
                    "-vn",
                    "-ar",
                    Integer.toString(sampleRate),
                    "-ac",
                    Integer.toString(channels),
                    "-c:a",
                    "libvorbis",
                    "-q:a",
                    Integer.toString(quality),
                    "-f",
                    "ogg",
                    tempOutput.toString());

            ProcessRunner.Result result = ProcessRunner.run(command, timeout);

            if (result.exitCode() != 0) {
              plugin.metrics().incrementFfmpegFailures();
              throw new IllegalStateException(
                  "FFmpeg conversion failed: " + ProcessRunner.cleanError(result));
            }

            if (!Files.isRegularFile(tempOutput) || Files.size(tempOutput) == 0) {
              throw new IllegalStateException(
                  "FFmpeg completed but output file was empty or not created");
            }

            try {
              Files.move(
                  tempOutput,
                  output,
                  StandardCopyOption.ATOMIC_MOVE,
                  StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
              Files.move(tempOutput, output, StandardCopyOption.REPLACE_EXISTING);
            }

            return output;
          } finally {
            if (tempOutput != null) {
              try {
                Files.deleteIfExists(tempOutput);
              } catch (IOException ignored) {
              }
            }
          }
        },
        "Could not run FFmpeg");
  }

  /**
   * Measures track energy in [0.10, 0.95] via FFmpeg {@code volumedetect}, returning {@code null}
   * gracefully if the file is missing or measurement fails.
   */
  public CompletableFuture<Double> measureEnergy(Path audioFile) {
    if (audioFile == null || !Files.isRegularFile(audioFile) || ffmpegExecutor.isShutdown()) {
      return CompletableFuture.completedFuture(null);
    }
    try {
      return ProcessRunner.supplyCancellable(
          ffmpegExecutor,
          () -> {
            if (!Files.isRegularFile(audioFile)) {
              return null;
            }
            List<String> command =
                List.of(
                    executable,
                    "-nostdin",
                    "-hide_banner",
                    "-i",
                    audioFile.toString(),
                    "-af",
                    "volumedetect",
                    "-f",
                    "null",
                    "-");
            try {
              ProcessRunner.Result result = ProcessRunner.run(command, timeout);
              if (result.exitCode() != 0) {
                return null;
              }
              Double meanDb = parseMeanVolumeDb(result.stderr());
              if (meanDb == null) {
                meanDb = parseMeanVolumeDb(result.stdout());
              }
              return meanDb != null ? mapMeanVolumeDbToEnergy(meanDb) : null;
            } catch (InterruptedException ie) {
              Thread.currentThread().interrupt();
              return null;
            } catch (Exception ignored) {
              return null;
            }
          },
          "Could not measure audio energy with FFmpeg");
    } catch (RuntimeException ignored) {
      return CompletableFuture.completedFuture(null);
    }
  }

  public static Double parseMeanVolumeDb(String output) {
    if (output == null || output.isBlank()) {
      return null;
    }
    Matcher matcher = MEAN_VOLUME_PATTERN.matcher(output);
    if (!matcher.find()) {
      return null;
    }
    try {
      double value = Double.parseDouble(matcher.group(1));
      return Double.isFinite(value) ? value : null;
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  public static double mapMeanVolumeDbToEnergy(double meanVolumeDb) {
    final double minDb = -36.0;
    final double maxDb = -6.0;
    final double minEnergy = 0.10;
    final double maxEnergy = 0.95;

    if (Double.isNaN(meanVolumeDb)) {
      return minEnergy;
    }
    double normalized = (meanVolumeDb - minDb) / (maxDb - minDb);
    double clamped = Math.max(0.0, Math.min(1.0, normalized));
    return minEnergy + clamped * (maxEnergy - minEnergy);
  }
}
