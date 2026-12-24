package dev.redbeastsam.vibesindev.audio;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class AudioFeaturesTest {
  private static byte[] signal(double bpm, int seconds, double amplitude) {
    int rate = AudioFeatures.SAMPLE_RATE;
    byte[] pcm = new byte[seconds * rate * 2];
    for (int i = 0; i < pcm.length / 2; i++) {
      double phase = i * bpm / (60 * rate);
      double pulse = bpm == 0 ? 1 : Math.exp(-25 * (phase - Math.floor(phase)));
      short sample = (short) (32767 * amplitude * pulse * Math.sin(2 * Math.PI * 200 * i / rate));
      pcm[2 * i] = (byte) sample;
      pcm[2 * i + 1] = (byte) (sample >> 8);
    }
    return pcm;
  }

  @Test
  void detectsSteadyPulsesAcrossTempos() {
    for (double bpm : new double[] {75, 90, 120, 128, 155, 180}) {
      var features = AudioFeatures.analyze(signal(bpm, 20, 0.8));
      assertNotNull(features.bpm(), "Missing tempo for " + bpm);
      assertEquals(bpm, features.bpm(), 2.0);
      assertTrue(features.dynamicRange() > 0);
    }
  }

  @Test
  void levelRespondsToGainIndependentlyOfTempo() {
    var quiet = AudioFeatures.analyze(signal(120, 12, 0.20));
    var loud = AudioFeatures.analyze(signal(120, 12, 0.80));
    assertEquals(12.04, loud.loudness() - quiet.loudness(), 0.1);
    assertTrue(quiet.energy() < loud.energy());
    assertEquals(quiet.bpm(), loud.bpm(), 0.1);
    assertEquals(quiet.activity(), loud.activity(), 0.001);
  }

  @Test
  void noPulseForSilenceShortAudioOrContinuousTone() {
    assertNull(AudioFeatures.analyze(new byte[0]));
    assertNull(AudioFeatures.analyze(new byte[160000]));
    assertNull(AudioFeatures.analyze(signal(100, 2, 0.3)).bpm());
    assertNull(AudioFeatures.analyze(signal(0, 10, 0.3)).bpm());
  }

  @Test
  void activitySeparatesPercussiveAndSustainedSound() {
    var steady = AudioFeatures.analyze(signal(0, 12, 0.8));
    var pulsed = AudioFeatures.analyze(signal(120, 12, 0.8));
    assertTrue(pulsed.activity() > steady.activity());
    assertTrue(pulsed.activity() <= 1 && steady.activity() >= 0);
  }
}
