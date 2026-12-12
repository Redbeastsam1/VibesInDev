package dev.redbeastsam.vibesindev.audio;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.bukkit.configuration.file.FileConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FFmpegEnergyTest {

  private static FFmpegManager createManager(String executable) {
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    FileConfiguration config = mock(FileConfiguration.class);
    when(plugin.getConfig()).thenReturn(config);
    when(config.getString("tools.ffmpeg", "ffmpeg")).thenReturn(executable);
    when(config.getLong("tools.process-timeout-seconds", 300)).thenReturn(10L);
    when(config.getInt("limits.max-concurrent-ffmpeg", 2)).thenReturn(1);
    return new FFmpegManager(plugin);
  }

  @Test
  void parseMeanVolumeDbExtractsValueFromVolumedetectOutput() {
    String sampleStderr =
        "[Parsed_volumedetect_0 @ 000001a2b3c4] n_samples: 8820000\n"
            + "[Parsed_volumedetect_0 @ 000001a2b3c4] mean_volume: -14.2 dB\n"
            + "[Parsed_volumedetect_0 @ 000001a2b3c4] max_volume: -0.5 dB\n"
            + "[Parsed_volumedetect_0 @ 000001a2b3c4] histogram_0db: 42\n";

    Double parsed = FFmpegManager.parseMeanVolumeDb(sampleStderr);
    assertNotNull(parsed);
    assertEquals(-14.2, parsed, 1e-6);

    assertEquals(0.0, FFmpegManager.parseMeanVolumeDb("mean_volume: 0.0 dB"), 1e-6);
    assertEquals(-36.0, FFmpegManager.parseMeanVolumeDb("mean_volume: -36 dB"), 1e-6);
    assertEquals(1.5, FFmpegManager.parseMeanVolumeDb("mean_volume: +1.5 dB"), 1e-6);
  }

  @Test
  void parseMeanVolumeDbReturnsNullOnMissingOrInvalidOutput() {
    assertNull(FFmpegManager.parseMeanVolumeDb(null));
    assertNull(FFmpegManager.parseMeanVolumeDb(""));
    assertNull(FFmpegManager.parseMeanVolumeDb("   \n  "));
    assertNull(FFmpegManager.parseMeanVolumeDb("max_volume: -1.0 dB"));
    assertNull(FFmpegManager.parseMeanVolumeDb("mean_volume: -inf dB"));
  }

  @Test
  void mapMeanVolumeDbToEnergyClampsAndInterpolatesLinearly() {
    assertEquals(0.10, FFmpegManager.mapMeanVolumeDbToEnergy(-36.0), 1e-9);
    assertEquals(0.10, FFmpegManager.mapMeanVolumeDbToEnergy(-60.0), 1e-9);
    assertEquals(0.95, FFmpegManager.mapMeanVolumeDbToEnergy(-6.0), 1e-9);
    assertEquals(0.95, FFmpegManager.mapMeanVolumeDbToEnergy(0.0), 1e-9);
    assertEquals(0.525, FFmpegManager.mapMeanVolumeDbToEnergy(-21.0), 1e-9);

    double expected = 0.10 + ((-14.2 + 36.0) / 30.0) * 0.85;
    assertEquals(expected, FFmpegManager.mapMeanVolumeDbToEnergy(-14.2), 1e-9);

    assertEquals(0.10, FFmpegManager.mapMeanVolumeDbToEnergy(Double.NaN), 1e-9);
    assertEquals(0.10, FFmpegManager.mapMeanVolumeDbToEnergy(Double.NEGATIVE_INFINITY), 1e-9);
    assertEquals(0.95, FFmpegManager.mapMeanVolumeDbToEnergy(Double.POSITIVE_INFINITY), 1e-9);
  }

  @Test
  void measureEnergyReturnsNullGracefullyWhenFileMissingOrFfmpegFails(@TempDir Path tempDir)
      throws Exception {
    FFmpegManager ffmpeg = createManager("nonexistent-ffmpeg-binary-for-test");
    try {
      assertNull(ffmpeg.measureEnergy(null).get(5, TimeUnit.SECONDS));

      Path missing = tempDir.resolve("does-not-exist.ogg");
      assertNull(ffmpeg.measureEnergy(missing).get(5, TimeUnit.SECONDS));

      Path dummyFile = tempDir.resolve("dummy.ogg");
      Files.write(dummyFile, new byte[] {1, 2, 3, 4});
      assertNull(ffmpeg.measureEnergy(dummyFile).get(5, TimeUnit.SECONDS));
    } finally {
      ffmpeg.shutdown();
    }
  }
}
