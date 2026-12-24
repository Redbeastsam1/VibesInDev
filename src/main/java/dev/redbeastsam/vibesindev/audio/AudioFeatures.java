package dev.redbeastsam.vibesindev.audio;

import java.util.Arrays;

/** RMS level in dBFS, frame-level spread in dB, estimated pulse rate, normalized energy and activity. */
public record AudioFeatures(double loudness, double dynamicRange, Double bpm, double energy, double activity) {
  static final int SAMPLE_RATE = 8000;
  private static final int FRAMES_PER_SECOND = 100;
  private static final int FRAME = SAMPLE_RATE / FRAMES_PER_SECOND;

  /** Signed 16-bit little-endian mono PCM. Silence and empty decodes have no usable features. */
  static AudioFeatures analyze(byte[] pcm) {
    int frames = pcm.length / (2 * FRAME);
    if (frames == 0) return null;
    double[] levels = new double[frames];
    double[] attacks = new double[frames];
    double total = 0, bass = 0, previous = 0;
    double motion = 0, bandSum = 0, treblePower = 0;
    double lastBass = 0, lastBody = 0, lastHigh = 0;
    for (int i = 0, pos = 0; i < frames; i++) {
      double power = 0, low = 0, body = 0, high = 0;
      for (int j = 0; j < FRAME; j++, pos += 2) {
        double sample = ((pcm[pos] & 255) | (pcm[pos + 1] << 8)) / 32768.0;
        bass += 0.13 * (sample - bass);
        double treble = sample - previous;
        previous = sample;
        power += sample * sample;
        low += bass * bass;
        body += (sample - bass) * (sample - bass);
        high += treble * treble;
      }
      total += power;
      treblePower += high;
      levels[i] = 10 * Math.log10(Math.max(1e-10, power / FRAME));
      // Positive changes highlight percussion even when vocals dominate the overall level.
      low = Math.sqrt(low);
      body = Math.sqrt(body);
      high = Math.sqrt(high);
      if (i > 0) {
        attacks[i] = Math.max(0, low - lastBass) + Math.max(0, body - lastBody)
            + Math.max(0, high - lastHigh);
      }
      motion += attacks[i];
      bandSum += low + body + high;
      lastBass = low;
      lastBody = body;
      lastHigh = high;
    }
    double meanPower = total / (frames * FRAME);
    if (meanPower < 1e-8) return null;
    double db = 10 * Math.log10(meanPower);
    Arrays.sort(levels);
    int first = 0;
    while (first < frames - 1 && levels[first] < db - 35) first++;
    int span = frames - 1 - first;
    double range = levels[first + 9 * span / 10] - levels[first + span / 10];
    // A gain-independent cue for calm vs driving arrangements. Normalize the strength of
    // attacks by band amplitudes and brightness by RMS, using the existing tempo pass.
    double movement = Math.min(1, 5 * motion / bandSum);
    double brightness = Math.min(1, Math.sqrt(treblePower / total));
    double activity = 0.65 * movement + 0.35 * brightness;
    return new AudioFeatures(db, range, estimateTempo(attacks),
        FFmpegManager.mapMeanVolumeDbToEnergy(db), activity);
  }

  private static Double estimateTempo(double[] attacks) {
    if (attacks.length < 8 * FRAMES_PER_SECOND) return null;
    double[] pulse = new double[attacks.length];
    double sum = 0;
    for (int i = 1; i < pulse.length - 1; i++) {
      pulse[i] = (attacks[i - 1] + 2 * attacks[i] + attacks[i + 1]) / 4;
      sum += pulse[i];
    }
    double mean = sum / pulse.length;
    int peaks = 0;
    double power = 0;
    for (int i = 0; i < pulse.length; i++) {
      if (i > 0 && i + 1 < pulse.length && pulse[i] > 2 * mean
          && pulse[i] > pulse[i - 1] && pulse[i] >= pulse[i + 1]) peaks++;
      pulse[i] -= mean;
      power += pulse[i] * pulse[i];
    }
    if (power < 1e-8 || peaks < pulse.length / (2 * FRAMES_PER_SECOND)) return null;

    // Check the beat and its next repetition. Favor the shorter period on octave ties.
    int minLag = 60 * FRAMES_PER_SECOND / 200;
    int maxLag = 60 * FRAMES_PER_SECOND / 60;
    double[] correlation = new double[2 * maxLag + 2];
    for (int lag = minLag - 1; lag < correlation.length; lag++) {
      double dot = 0;
      for (int i = lag; i < pulse.length; i++) dot += pulse[i] * pulse[i - lag];
      correlation[lag] = dot / power;
    }
    double best = 0;
    int period = 0;
    for (int lag = minLag; lag <= maxLag; lag++) {
      double second = Math.max(correlation[2 * lag],
          Math.max(correlation[2 * lag - 1], correlation[2 * lag + 1]));
      double score = 0.7 * correlation[lag] + 0.3 * second;
      if (score > best) {
        best = score;
        period = lag;
      }
    }
    if (best < 0.12 || correlation[period] < 0.10) return null;
    // A longer multiple can align more precisely with the 10 ms frame grid
    // (e.g. 100 frames vs 33.33). Prefer the fundamental only with a strong peak.
    for (int divisor = 3; divisor >= 2; divisor--) {
      int shorter = (int) Math.round((double) period / divisor);
      if (shorter >= minLag && correlation[shorter] > 0.55
          && correlation[shorter] >= 0.82 * correlation[period]) {
        period = shorter;
        break;
      }
    }
    double left = correlation[period - 1], right = correlation[period + 1];
    double curvature = 2 * correlation[period] - left - right;
    double offset = curvature > 0 ? Math.clamp((right - left) / (2 * curvature), -0.5, 0.5) : 0;
    return 60.0 * FRAMES_PER_SECOND / Math.clamp(period + offset, minLag, maxLag);
  }
}
