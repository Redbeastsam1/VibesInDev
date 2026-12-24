package dev.redbeastsam.vibesindev.recommendation;

import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Maximal Marginal Relevance (MMR) re-ranking and temperature-weighted softmax sampling. */
public final class CandidateSelector {
  private CandidateSelector() {}

  public static double similarity(Track a, Track b, Map<String, List<String>> artistGenres) {
    if (a == null || b == null) return 0.0;

    // 1. Same artist
    if (ArtistNames.sameArtist(a.artist(), b.artist())) {
      return 1.0;
    }

    // 2. Same canonical / composition title (cover / live / remix)
    String compA = RecordingIdentity.compositionTitleKey(a.title(), a.artist());
    String compB = RecordingIdentity.compositionTitleKey(b.title(), b.artist());
    if (!compA.isEmpty() && compA.equals(compB)
        && (CandidateFilter.isVersionOrLive(a.title()) || CandidateFilter.isVersionOrLive(b.title()))) {
      return 0.9;
    }

    // 3. Jaccard similarity of genre sets * 0.6
    if (artistGenres != null) {
      List<String> gA = artistGenres.get(ArtistNames.normalize(a.artist()));
      List<String> gB = artistGenres.get(ArtistNames.normalize(b.artist()));
      if (gA != null && !gA.isEmpty() && gB != null && !gB.isEmpty()) {
        Set<String> setA = new HashSet<>(gA);
        Set<String> setB = new HashSet<>(gB);
        int intersection = 0;
        for (String g : setA) {
          if (setB.contains(g)) intersection++;
        }
        int union = setA.size() + setB.size() - intersection;
        if (union > 0) {
          return ((double) intersection / union) * 0.6;
        }
      }
    }

    return 0.0;
  }

  public record MmrCandidate(RecommendationCandidate candidate, double mmrScore) {}

  public static List<MmrCandidate> greedyMmr(
      List<RecommendationCandidate> candidates,
      List<Track> recentTracks,
      Map<String, List<String>> artistGenres,
      double lambda,
      int maxSelect) {
    return greedyMmr(candidates, recentTracks, artistGenres, lambda, maxSelect, false);
  }

  static List<MmrCandidate> greedyMmr(
      List<RecommendationCandidate> candidates,
      List<Track> recentTracks,
      Map<String, List<String>> artistGenres,
      double lambda,
      int maxSelect,
      boolean adaptive) {
    if (candidates == null || candidates.isEmpty() || maxSelect <= 0) {
      return Collections.emptyList();
    }

    List<RecommendationCandidate> pool = new ArrayList<>(candidates);
    Collections.sort(pool);
    // Multiple providers can return the same recording under different IDs. Keep
    // its highest-scoring candidate so duplicate uploads do not crowd out variety.
    final int shortlistSize = 15;
    List<RecommendationCandidate> unique = new ArrayList<>();
    List<RecommendationCandidate> overflow = new ArrayList<>();
    Set<String> artists = new HashSet<>();
    for (RecommendationCandidate candidate : pool) {
      String artist = ArtistNames.normalize(candidate.track().artist());
      if (lambda < 1.0 && !artist.isEmpty() && !artists.add(artist)) {
        overflow.add(candidate);
        continue;
      }
      if (addRecording(unique, candidate) && unique.size() == shortlistSize) break;
    }
    // Give lower-ranked artists a chance before the shortlist is cut. Fill any spare
    // slots in score order, including when only one artist has suitable songs.
    for (RecommendationCandidate candidate : overflow) {
      if (unique.size() == shortlistSize) break;
      addRecording(unique, candidate);
    }
    pool = unique;

    // Keep the maximum similarity seen so far. Each pair only needs to be compared
    // once, even when the recent artist window expands for a large pool.
    double[] maxSim = new double[pool.size()];
    if (recentTracks != null) {
      for (int i = 0; i < pool.size(); i++) {
        for (Track ctx : recentTracks) {
          double s = similarity(pool.get(i).track(), ctx, artistGenres);
          maxSim[i] = Math.max(maxSim[i], s <= 0.6 ? s * 0.15 : s);
        }
      }
    }
    List<MmrCandidate> selected = new ArrayList<>();
    int targetCount = Math.min(maxSelect, pool.size());
    while (selected.size() < targetCount) {
      double bestMmr = -Double.MAX_VALUE;
      int best = -1;
      for (int i = 0; i < pool.size(); i++) {
        if (pool.get(i) == null) continue;
        double mmr = lambda * pool.get(i).score() - (1.0 - lambda) * maxSim[i];
        if (mmr > bestMmr) {
          bestMmr = mmr;
          best = i;
        }
      }
      if (best < 0) break;
      var pick = pool.set(best, null);
      selected.add(new MmrCandidate(pick, bestMmr));
      if (selected.size() == targetCount) break;
      for (int i = 0; i < pool.size(); i++) {
        if (pool.get(i) == null) continue;
        double s = similarity(pool.get(i).track(), pick.track(), artistGenres);
        // In a sparse pool, an unplayed alternative sharing an artist isn't a
        // recent play. Keep full penalties for actual history and duplicate versions.
        if (adaptive && pool.size() < maxSelect && s == 1.0) s = 0.35;
        else if (s <= 0.6) s *= 0.25;
        maxSim[i] = Math.max(maxSim[i], s);
      }
    }
    return selected;
  }

  /** Share probability among competitive picks without raising the scores of distant matches.
   * Feed the same scores to sampling and telemetry. Greedy ranking is never adjusted. */
  static List<MmrCandidate> spreadCloseScores(List<MmrCandidate> ranked, double temperature) {
    if (temperature <= 0 || ranked.size() < 3) return ranked;
    double best = ranked.getFirst().mmrScore();
    double band = Math.min(0.04, temperature / 2);
    if (best - ranked.get(2).mmrScore() > band) return ranked;
    var adjusted = new ArrayList<MmrCandidate>(ranked.size());
    for (var pick : ranked) {
      double gap = best - pick.mmrScore();
      // Reduce small gaps smoothly and taper the bonus to zero at two bands.
      double lift = 0.65 * Math.max(0, Math.min(gap, 2 * band - gap));
      adjusted.add(new MmrCandidate(pick.candidate(), pick.mmrScore() + lift));
    }
    return adjusted;
  }

  /** Shift probability only among measured tracks. Subtracting the change in log partition
   * keeps their combined softmax mass constant, even when the pool is mostly unmeasured. */
  static List<MmrCandidate> balanceStationEnergy(List<MmrCandidate> ranked,
      Map<String, Double> adjustments, double temperature) {
    if (adjustments.isEmpty()) return ranked;
    int count = 0;
    double before = Double.NEGATIVE_INFINITY;
    double after = Double.NEGATIVE_INFINITY;
    for (var pick : ranked) {
      Double delta = adjustments.get(pick.candidate().track().id());
      if (delta == null) continue;
      count++;
      before = Math.max(before, pick.mmrScore());
      after = Math.max(after, pick.mmrScore() + delta);
    }
    if (count < 2) return ranked;
    double shift = after - before;
    if (temperature > 0) {
      double original = 0, changed = 0;
      for (var pick : ranked) {
        Double delta = adjustments.get(pick.candidate().track().id());
        if (delta == null) continue;
        original += Math.exp((pick.mmrScore() - before) / temperature);
        changed += Math.exp((pick.mmrScore() + delta - after) / temperature);
      }
      shift += temperature * Math.log(changed / original);
    }
    var balanced = new ArrayList<MmrCandidate>(ranked.size());
    for (var pick : ranked) {
      Double delta = adjustments.get(pick.candidate().track().id());
      balanced.add(delta == null ? pick
          : new MmrCandidate(pick.candidate(), pick.mmrScore() + delta - shift));
    }
    return balanced;
  }

  private static boolean addRecording(
      List<RecommendationCandidate> unique, RecommendationCandidate candidate) {
    for (var existing : unique) {
      if (RecordingIdentity.sameRecording(existing.track(), candidate.track())) return false;
    }
    return unique.add(candidate);
  }

  public static double[] computeSoftmaxProbabilities(
      List<MmrCandidate> mmrList, double temperature) {
    if (mmrList == null || mmrList.isEmpty()) {
      return new double[0];
    }

    if (temperature <= 0.0 || mmrList.size() == 1) {
      double[] probs = new double[mmrList.size()];
      int bestIdx = 0;
      double bestScore = mmrList.get(0).mmrScore();
      for (int i = 1; i < mmrList.size(); i++) {
        if (mmrList.get(i).mmrScore() > bestScore) {
          bestScore = mmrList.get(i).mmrScore();
          bestIdx = i;
        }
      }
      probs[bestIdx] = 1.0;
      return probs;
    }

    double maxScore = -Double.MAX_VALUE;
    for (MmrCandidate c : mmrList) {
      if (c.mmrScore() > maxScore) maxScore = c.mmrScore();
    }

    double[] expWeights = new double[mmrList.size()];
    double sumExp = 0.0;
    for (int i = 0; i < mmrList.size(); i++) {
      double v = Math.exp((mmrList.get(i).mmrScore() - maxScore) / temperature);
      expWeights[i] = v;
      sumExp += v;
    }

    double[] probs = new double[mmrList.size()];
    if (sumExp <= 0.0 || Double.isNaN(sumExp)) {
      probs[0] = 1.0;
      return probs;
    }
    for (int i = 0; i < mmrList.size(); i++) {
      probs[i] = expWeights[i] / sumExp;
    }
    return probs;
  }

  public static RecommendationCandidate softmaxSample(
      List<MmrCandidate> mmrList, double temperature, Random random) {
    if (mmrList == null || mmrList.isEmpty()) {
      return null;
    }

    double[] probs = computeSoftmaxProbabilities(mmrList, temperature);
    if (probs.length == 0) return null;

    if (temperature <= 0.0 || mmrList.size() == 1) {
      for (int i = 0; i < probs.length; i++) {
        if (probs[i] == 1.0) return mmrList.get(i).candidate();
      }
      return mmrList.get(0).candidate();
    }

    Random rng = (random != null) ? random : new Random();
    double r = rng.nextDouble();
    double running = 0.0;
    for (int i = 0; i < mmrList.size(); i++) {
      running += probs[i];
      if (running >= r) {
        return mmrList.get(i).candidate();
      }
    }

    return mmrList.get(mmrList.size() - 1).candidate();
  }
}
