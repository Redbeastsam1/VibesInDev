package dev.redbeastsam.vibesindev.recommendation;

import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * In-memory, non-persisted session context tracking the last completed tracks, an exponentially
 * decayed genre centroid (0.7 per track), and continuity calculation.
 */
@SuppressWarnings("null")
public final class SessionContext {
  public record CompletedTrack(
      Track track, List<String> genres, int releaseYear, String language) {}

  private record SkippedEntry(String artistNorm, List<String> genres, long completedAt) {}

  private static final int MAX_COMPLETED_TRACKS = 8;
  private static final int MAX_EARLY_SKIPS = 6;
  private static final double GENRE_DECAY_FACTOR = 0.70;

  private final Deque<CompletedTrack> completedTracks = new ArrayDeque<>();
  private final Map<String, Double> genreCentroid = new HashMap<>();
  private final Deque<SkippedEntry> earlySkips = new ArrayDeque<>();
  private final Map<String, Double> skippedGenreCentroid = new HashMap<>();
  private long completedCount;
  private Random random = new Random();
  private MinecraftContextSampler.ContextSnapshot minecraftContext;

  public void setMinecraftContext(MinecraftContextSampler.ContextSnapshot context) {
    this.minecraftContext = context;
  }

  public MinecraftContextSampler.ContextSnapshot getMinecraftContext() {
    return minecraftContext;
  }

  public void setRandom(Random random) {
    this.random = (random != null) ? random : new Random();
  }

  public synchronized void recordCompletedTrack(
      Track track, List<String> genres, int releaseYear, String language) {
    if (track == null) return;
    completedTracks.addFirst(
        new CompletedTrack(
            track, PlayerTasteProfile.cleanGenreList(genres), releaseYear, language));
    while (completedTracks.size() > MAX_COMPLETED_TRACKS) {
      completedTracks.removeLast();
    }
    completedCount++;
    recalculateSkippedGenreCentroid();
    recalculateGenreCentroid();
  }

  public synchronized void recordEarlySkip(Track track, List<String> genres) {
    String artistNorm =
        (track != null && track.artist() != null) ? ArtistNames.normalize(track.artist()) : "";
    List<String> cleanGenres = PlayerTasteProfile.cleanGenreList(genres);
    if (artistNorm.isEmpty() && cleanGenres.isEmpty()) {
      return;
    }

    earlySkips.addFirst(new SkippedEntry(artistNorm, cleanGenres, completedCount));
    while (earlySkips.size() > MAX_EARLY_SKIPS) {
      earlySkips.removeLast();
    }
    recalculateSkippedGenreCentroid();
  }

  private void recalculateGenreCentroid() {
    List<List<String>> history = new ArrayList<>(completedTracks.size());
    for (CompletedTrack ct : completedTracks) {
      history.add(ct.genres());
    }
    populateDecayedCentroid(history, genreCentroid);
  }

  private void recalculateSkippedGenreCentroid() {
    skippedGenreCentroid.clear();
    int index = 0;
    for (SkippedEntry se : earlySkips) {
      double weight = Math.pow(GENRE_DECAY_FACTOR, index++)
          * Math.pow(0.75, completedCount - se.completedAt());
      if (!se.genres().isEmpty()) {
        for (String genre : se.genres()) {
          skippedGenreCentroid.merge(genre, weight / se.genres().size(), Double::sum);
        }
      }
    }
    double norm = Math.sqrt(skippedGenreCentroid.values().stream().mapToDouble(v -> v * v).sum());
    if (norm > 0) skippedGenreCentroid.replaceAll((genre, mass) -> mass / norm);
  }

  private static void populateDecayedCentroid(
      List<List<String>> genreHistory, Map<String, Double> target) {
    target.clear();
    if (genreHistory.isEmpty()) return;

    Map<String, Double> rawMass = new HashMap<>();
    int index = 0;

    for (List<String> gList : genreHistory) {
      double trackWeight = Math.pow(GENRE_DECAY_FACTOR, index);
      if (gList != null && !gList.isEmpty()) {
        double perTagWeight = trackWeight / gList.size();
        for (String g : gList) {
          rawMass.merge(g, perTagWeight, Double::sum);
        }
      }
      index++;
    }

    double normSq = 0.0;
    for (double m : rawMass.values()) {
      normSq += m * m;
    }

    if (normSq > 0.0) {
      double norm = Math.sqrt(normSq);
      for (Map.Entry<String, Double> e : rawMass.entrySet()) {
        target.put(e.getKey(), e.getValue() / norm);
      }
    }
  }

  public synchronized Map<String, Double> getGenreCentroid() {
    return Collections.unmodifiableMap(new HashMap<>(genreCentroid));
  }

  /**
   * Computes cosine similarity between candidate genres and the session centroid unit vector.
   * Returns -1.0 if candidate has no genres or session centroid is empty (missing feature).
   */
  public synchronized double cosineSimilarity(List<String> candidateGenres) {
    return PlayerTasteProfile.genreCosineSimilarity(candidateGenres, genreCentroid, true);
  }

  /**
   * Determines the seed track for Stream C (YouTube Radio Mix): 70% probability: currentSeed 30%
   * probability: one of the previous 1 or 2 completed tracks before the current one (if available).
   */
  public synchronized Track getStreamCSeed(Track currentSeed) {
    if (currentSeed == null) {
      CompletedTrack first = completedTracks.peekFirst();
      return (first != null) ? first.track() : null;
    }

    List<Track> priorTracks = new ArrayList<>();
    for (CompletedTrack ct : completedTracks) {
      if (ct.track() != null && !PlayerTasteProfile.isSameSongOrRemix(ct.track(), currentSeed)) {
        priorTracks.add(ct.track());
        if (priorTracks.size() >= 2) break;
      }
    }

    if (priorTracks.isEmpty()) {
      return currentSeed;
    }

    float p = random.nextFloat();
    if (p < 0.70f) {
      return currentSeed;
    } else {
      int idx = random.nextInt(priorTracks.size());
      return priorTracks.get(idx);
    }
  }

  /**
   * Evaluates vibe continuity using session context: 0.50 * cosine(candidateGenres,
   * sessionCentroid) + 0.25 * sameArtistOrLineage + 0.15 * fromRadioOfSeed + 0.10 * eraProximity
   *
   * <p>Missing terms are redistributed pro-rata. Script matching has 0 weight.
   */
  public synchronized double calculateContinuity(
      Track candidate,
      List<String> candidateGenres,
      int candidateYear,
      Track seed,
      PlayerTasteProfile profile,
      boolean fromRadioOfSeed) {
    if (candidate == null) return 0.40;

    double weightedSum = 0.0;
    double availableWeight = 0.0;

    // 1. Genre centroid cosine similarity (weight 0.50)
    double genreCos = cosineSimilarity(candidateGenres);
    if (genreCos >= 0.0) {
      weightedSum += 0.50 * genreCos;
      availableWeight += 0.50;
    }

    // 2. Same artist or lineage (weight 0.25)
    double artistLineageScore = 0.0;
    if (seed != null) {
      if (ArtistNames.sameArtist(candidate.artist(), seed.artist())) {
        artistLineageScore = 1.0;
      } else if (profile != null) {
        Set<String> connected = profile.getConnectedArtists(seed.artist());
        String candNorm = ArtistNames.normalize(candidate.artist());
        if (connected.contains(candNorm)) {
          artistLineageScore = 0.75;
        }
      }
    }
    weightedSum += 0.25 * artistLineageScore;
    availableWeight += 0.25;

    // 3. From radio of seed (weight 0.15)
    double radioScore = fromRadioOfSeed ? 1.0 : 0.0;
    weightedSum += 0.15 * radioScore;
    availableWeight += 0.15;

    // 4. Era proximity (weight 0.10)
    int seedYear = getSeedOrSessionAverageYear();
    if (candidateYear > 1900 && seedYear > 1900) {
      int diff = Math.abs(candidateYear - seedYear);
      double eraScore = Math.max(0.0, 1.0 - (diff / 20.0));
      weightedSum += 0.10 * eraScore;
      availableWeight += 0.10;
    }

    double baseContinuity =
        (availableWeight <= 0.0)
            ? 0.40
            : Math.max(0.0, Math.min(1.0, weightedSum / availableWeight));

    double skipPenalty = calculateEarlySkipPenalty(candidate, candidateGenres);
    return Math.max(0.0, Math.min(1.0, baseContinuity - skipPenalty));
  }

  private double calculateEarlySkipPenalty(Track candidate, List<String> candidateGenres) {
    if (earlySkips.isEmpty()) {
      return 0.0;
    }

    double artistPenalty = 0.0;
    String candArtist = candidate.artist();
    if (candArtist != null && !candArtist.isBlank()) {
      int idx = 0;
      for (SkippedEntry skipped : earlySkips) {
        if (!skipped.artistNorm().isEmpty()
            && ArtistNames.sameArtist(candArtist, skipped.artistNorm())) {
          double decay = Math.pow(0.75, idx + completedCount - skipped.completedAt());
          artistPenalty = Math.max(artistPenalty, 0.35 * decay);
          break;
        }
        idx++;
      }
    }

    double genrePenalty = 0.0;
    if (!skippedGenreCentroid.isEmpty()) {
      double skipGenreCos =
          PlayerTasteProfile.genreCosineSimilarity(candidateGenres, skippedGenreCentroid, true);
      if (skipGenreCos >= 0.25) {
        long mostRecentGenreSkip = earlySkips.stream()
            .filter(entry -> !entry.genres().isEmpty())
            .findFirst().orElseThrow().completedAt();
        genrePenalty = 0.30 * skipGenreCos
            * Math.pow(0.75, completedCount - mostRecentGenreSkip);
      }
    }

    // A skip is a short-term signal, not a permanent dislike. Successful listening
    // gradually restores the affected artists and genres to the session mix.
    return Math.min(0.60, artistPenalty + genrePenalty);
  }

  private int getSeedOrSessionAverageYear() {
    for (CompletedTrack ct : completedTracks) {
      if (ct.releaseYear() > 1900) {
        return ct.releaseYear();
      }
    }
    return 0;
  }
}
