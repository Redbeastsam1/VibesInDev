package dev.redbeastsam.vibesindev.recommendation;

import dev.redbeastsam.vibesindev.cache.TrackCache.TrackFeatures;
import java.util.List;
import java.util.Map;

/** Audio evidence only. A missing measurement contributes neither a reward nor a penalty. */
record AudioTransition(Double energyMatch, Double tempoMatch, Double activityMatch) {
  private static final double[] WEIGHTS = {1.0, 0.4, 0.2};

  static AudioTransition compare(List<String> window, Map<String, TrackFeatures> features,
      TrackFeatures candidate) {
    if (candidate == null) return new AudioTransition(null, null, null);
    double activity = 0, activityWeight = 0;
    double energy = 0, tempo = 0, energyWeight = 0, tempoWeight = 0;
    for (int i = 0; i < Math.min(window.size(), WEIGHTS.length); i++) {
      TrackFeatures previous = features.get(window.get(i));
      if (previous == null) continue;
      Double match = levelMatch(previous.energy(), candidate.energy());
      if (match != null) {
        double level = match;
        if (validRange(previous.dynamicRange()) && validRange(candidate.dynamicRange())) {
          double gap = Math.abs(previous.dynamicRange() - candidate.dynamicRange());
          level = 0.85 * level + 0.15 * Math.max(0, 1 - gap / 12);
        }
        energy += WEIGHTS[i] * level;
        energyWeight += WEIGHTS[i];
      }
      if (validActivity(previous.activity()) && validActivity(candidate.activity())) {
        double gap = Math.abs(previous.activity() - candidate.activity());
        activity += WEIGHTS[i] * closeness(gap, 0.015, 0.10);
        activityWeight += WEIGHTS[i];
      }
      Double pulse = tempoSimilarity(previous.bpm(), candidate.bpm());
      if (pulse != null) {
        tempo += WEIGHTS[i] * pulse;
        tempoWeight += WEIGHTS[i];
      }
    }
    return new AudioTransition(average(energy, energyWeight), average(tempo, tempoWeight),
        average(activity, activityWeight));
  }

  static boolean hasEnergy(TrackFeatures features) {
    return features != null && features.energy() != null
        && features.energy() >= 0 && features.energy() <= 1;
  }

  static Double levelMatch(Double a, Double b) {
    Double similarity = RecommendationEngine.energyTransitionMatch(a, b);
    return similarity == null ? null : closeness(1 - similarity, 0.025, 0.15);
  }

  /** Keep a matching beat or an older completion from hiding a large immediate jump. */
  static double jumpPenalty(TrackFeatures current, TrackFeatures next, double weight) {
    return weight > 0 ? weight * jumpRisk(current, next) : 0;
  }

  static double jumpRisk(TrackFeatures current, TrackFeatures next) {
    if (current == null || next == null) return 0;
    Double similarity = RecommendationEngine.energyTransitionMatch(current.energy(), next.energy());
    if (similarity == null) return 0;
    // Fade in above roughly 3 dB, reaching full strength around 6 dB.
    return Math.clamp((1 - similarity - 0.085) / 0.085, 0, 1);
  }

  /** A smooth step back toward the manual selection beats another step away.
   * Never reward an abrupt jump back, and leave unmeasured discoveries neutral. */
  static double stationAdjustment(TrackFeatures origin, TrackFeatures current,
      TrackFeatures next, double weight) {
    if (weight <= 0 || !hasEnergy(origin) || !hasEnergy(current) || !hasEnergy(next)) return 0;
    double gap = Math.abs(origin.energy() - next.energy());
    double progress = Math.abs(origin.energy() - current.energy()) - gap;
    double fit = (0.07 - gap) / 0.12 + 0.45 * Math.clamp(progress / 0.08, -1, 1);
    // Fade out credit for returning as the immediate jump penalty comes into play.
    double step = Math.abs(current.energy() - next.energy());
    double ceiling = Math.clamp((0.15 - step) / 0.065, 0, 1);
    return weight * (Math.clamp(fit, -1, ceiling) - Math.clamp((step - 0.065) / 0.085, 0, 1));
  }

  static boolean comparable(TrackFeatures a, TrackFeatures b, double energyWeight, double tempoWeight,
      double moodWeight) {
    if (a == null || b == null) return false;
    return (energyWeight > 0 && RecommendationEngine.energyTransitionMatch(a.energy(), b.energy()) != null)
        || (tempoWeight > 0 && tempoSimilarity(a.bpm(), b.bpm()) != null)
        || (moodWeight > 0 && validActivity(a.activity()) && validActivity(b.activity()));
  }

  private static double closeness(double gap, double tolerance, double limit) {
    return Math.clamp((limit - gap) / (limit - tolerance), 0, 1);
  }

  private static boolean validActivity(Double activity) {
    return activity != null && Double.isFinite(activity) && activity >= 0 && activity <= 1;
  }

  private static boolean validRange(Double db) {
    return db != null && Double.isFinite(db) && db >= 0 && db <= 100;
  }

  private static Double average(double sum, double weight) {
    if (weight == 0) return null;
    // When the current track is unknown, soften evidence from older tracks toward neutral.
    return 0.5 + (sum / weight - 0.5) * Math.min(1, weight);
  }

  static Double tempoSimilarity(Double a, Double b) {
    if (a == null || b == null || !Double.isFinite(a) || !Double.isFinite(b)
        || a < 40 || b < 40 || a > 240 || b > 240) return null;
    double octaves = Math.abs(Math.log(a / b) / Math.log(2));
    // Half-time and double-time readings often describe the same pulse.
    double distance = Math.min(octaves, Math.abs(1 - octaves) + 0.055);
    return Math.max(0, 1 - distance / 0.36);
  }

  double adjustment(double energyWeight, double tempoWeight, double moodWeight, Double moodMatch) {
    double score = (energyMatch == null ? 0 : (energyMatch - 0.5) * energyWeight)
        + (tempoMatch == null ? 0 : (tempoMatch - 0.5) * tempoWeight)
        + (moodMatch == null ? 0 : (moodMatch - 0.5) * moodWeight);
    // Keep musical continuity a tie breaker even when all three cues agree.
    return Math.clamp(score, -0.09, 0.09);
  }
}
