package dev.redbeastsam.vibesindev.recommendation;

import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
  // Retain only local metadata, never audio. Follow links through recently completed
  // tracks only, so a skip or an unrelated manual selection breaks the chain.
  private final Map<String, List<RecommendationCandidate>> recentRadio = new LinkedHashMap<>();
  // One bounded snapshot per listener or party, independent of the rolling history.
  record Station(Track seed, List<RecommendationCandidate> radio,
      List<RecommendationCandidate> discoveries) {
    Station(Track seed) {
      this(seed, List.of(), List.of());
    }
  }

  private final Map<String, List<RecommendationCandidate>> completedStations = new LinkedHashMap<>();

  private Station station;
  private long completedCount;
  private long stationStart;

  synchronized void startStation(Track seed) {
    station = new Station(seed);
    stationStart = completedCount;
    completedStations.clear();
    recentRadio.clear();
  }

  /** A prefetch can populate the chosen station but cannot replace it with an autoplay pick. */
  synchronized Station stationFor(Track current, List<RecommendationCandidate> radio) {
    if (station == null || current == null) return null;
    if (!Objects.equals(station.seed().id(), current.id())) {
      // On-demand scoring can run after completion, unlike a prefetch.
      if (!completedTracks.isEmpty()
          && Objects.equals(current.id(), completedTracks.getFirst().track().id())) {
        rememberCompletedStation(current, radio);
      }
      return station;
    }
    if (station.radio().isEmpty() && !radio.isEmpty()) {
      station = new Station(station.seed(), List.copyOf(radio.subList(0, Math.min(40, radio.size()))), List.of());
    }
    return null;
  }

  /** Count each completed neighbor once. Only direct neighbors of the original selection
   * may contribute, so a detour never becomes the basis of a new station. */
  private void rememberCompletedStation(Track track, List<RecommendationCandidate> radio) {
    if (radio == null || radio.isEmpty() || completedStations.containsKey(track.id())
        || station.radio().stream().noneMatch(c -> Objects.equals(c.track().id(), track.id()))) {
      return;
    }
    completedStations.put(track.id(), List.copyOf(radio.subList(0, Math.min(40, radio.size()))));
    while (completedStations.size() > MAX_COMPLETED_TRACKS) {
      completedStations.remove(completedStations.keySet().iterator().next());
    }
    if (completedStations.size() < 3) return;
    Map<String, Integer> votes = new HashMap<>();
    Map<String, RecommendationCandidate> songs = new LinkedHashMap<>();
    for (var list : completedStations.values()) {
      Set<String> seen = new java.util.HashSet<>();
      for (var c : list) {
        String id = c.track().id();
        if (id != null && seen.add(id)) {
          votes.merge(id, 1, Integer::sum);
          songs.putIfAbsent(id, c);
        }
      }
    }
    for (var c : station.radio()) songs.remove(c.track().id());
    songs.remove(station.seed().id());
    var discoveries = songs.values().stream()
        .filter(c -> votes.get(c.track().id()) >= 3)
        .sorted(java.util.Comparator.comparingInt(c -> -votes.get(c.track().id())))
        .limit(16).toList();
    station = new Station(station.seed(), station.radio(), discoveries);
  }

  private Random random = new Random();
  private volatile MinecraftContextSampler.ContextSnapshot minecraftContext;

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
    if (station == null) station = new Station(track);
    rememberCompletedStation(track, recentRadio.get(track.id()));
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

  synchronized List<RecommendationCandidate> relatedRadio(
      Track seed, List<RecommendationCandidate> current) {
    if (seed == null || seed.id() == null || current.isEmpty()) return List.of();
    List<RecommendationCandidate> previous = List.of();
    for (CompletedTrack completed : completedTracks) {
      String id = completed.track().id();
      if (seed.id().equals(id)) continue;
      List<RecommendationCandidate> neighbors = recentRadio.get(id);
      if (neighbors != null && neighbors.stream().anyMatch(c -> seed.id().equals(c.track().id()))) {
        previous = neighbors;
      }
      break; // only the most recent different track can bridge two radio lists
    }
    recentRadio.put(seed.id(), List.copyOf(current));
    while (recentRadio.size() > 3) recentRadio.remove(recentRadio.keySet().iterator().next());
    return previous;
  }

  public synchronized void recordEarlySkip(Track track, List<String> genres) {
    recentRadio.clear();
    if (station != null && track != null && Objects.equals(track.id(), station.seed().id())) {
      station = null;
      stationStart = completedCount;
      completedStations.clear();
    }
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

  /** Count the current track only once, whether preloading or ranking after completion. */
  record TransitionHistory(Track current, List<CompletedTrack> prior) {
    List<String> ids(boolean includeOlder) {
      if (current == null || current.id() == null) return List.of();
      List<String> ids = new ArrayList<>();
      ids.add(current.id());
      for (var entry : prior) {
        if (!includeOlder && ids.size() == 3) break;
        ids.add(entry.track().id());
      }
      return ids;
    }
  }

  /** Only completions since the most recent manual choice can inform the next transition. */
  synchronized TransitionHistory transitionHistory(Track current) {
    List<CompletedTrack> prior = new ArrayList<>();
    Set<String> seen = new java.util.HashSet<>();
    if (current != null) seen.add(current.id());
    long remaining = completedCount - stationStart;
    for (var entry : completedTracks) {
      if (remaining-- <= 0) break;
      String id = entry.track().id();
      if (id != null && seen.add(id)) prior.add(entry);
    }
    return new TransitionHistory(current, List.copyOf(prior));
  }

  synchronized long completedTrackCount() {
    return completedCount;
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

    // With a saved station we already have a second source. Keep the live lookup
    // on the current song instead of occasionally losing that connection.
    if (station != null && (!station.radio().isEmpty()
        || Objects.equals(station.seed().id(), currentSeed.id()))) return currentSeed;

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
    return calculateContinuity(candidate, candidateGenres, candidateYear, seed, profile,
        fromRadioOfSeed, -1.0);
  }

  synchronized double calculateContinuity(
      Track candidate, List<String> candidateGenres, int candidateYear, Track seed,
      PlayerTasteProfile profile, boolean fromRadioOfSeed, double stationMatch) {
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
        Double strength = profile.getConnectedArtistsWithStrengths(seed.artist())
            .get(ArtistNames.normalize(candidate.artist()));
        if (strength != null && Double.isFinite(strength)) {
          artistLineageScore = 0.75 * Math.clamp(strength, 0, 1);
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

    // An independent link to the original song can qualify a new artist for Explore
    // even without genre tags. Apply early-skip penalties after combining evidence.
    if (stationMatch >= 0.0) {
      weightedSum += 0.35 * stationMatch;
      availableWeight += 0.35;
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
