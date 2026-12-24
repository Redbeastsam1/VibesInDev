package dev.redbeastsam.vibesindev.recommendation;

import com.google.gson.Gson;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-dimensional taste profile modeling a player's implicit and explicit musical tastes.
 *
 * <p>Integrates:
 *
 * <ul>
 *   <li>Real Spotify top artists (short-term 4-week + medium-term 6-month)
 *   <li>Real Spotify micro-genre distributions
 *   <li>In-game play frequency and recency from SQLite history
 *   <li>Custom in-game playlist additions ($2.5\times$ weight)
 *   <li>Fatigue blacklist (hard 20-track / 45-minute cooldown)
 * </ul>
 */
@SuppressWarnings("null")
public final class PlayerTasteProfile {
  private static final Gson GSON = new Gson();
  private static final int MAX_AFFINITY_CACHE_SIZE = 2048;
  private static final int MAX_RECENT_EARLY_SKIPS = 512;
  private static final long EARLY_SKIP_WINDOW_MS = 24L * 3600_000L;

  /** Timestamped record of a played track to enforce time-based and count-based cooldowns. */
  public record FatigueEntry(String trackId, String artist, String title, long playedAt) {}

  private final UUID playerUuid;
  // A profile is usable immediately while the manager loads its saved values. Replay
  // feedback in order on top of those values so a quick like or skip is never overwritten.
  private List<Runnable> pendingFeedback;

  synchronized void beginLoad() {
    pendingFeedback = new ArrayList<>();
  }

  synchronized void finishLoad() {
    List<Runnable> pending = pendingFeedback;
    pendingFeedback = null;
    if (pending != null) pending.forEach(Runnable::run);
  }

  private boolean defer(Runnable action) {
    if (pendingFeedback == null) return false;
    pendingFeedback.add(action);
    return true;
  }


  /** Normalized artist affinities: artist name (lowercase) -> affinity weight (0.0 to 1.0). */
  private final Map<String, Double> artistAffinities = new ConcurrentHashMap<>();

  /** Timestamps of last affinity updates per artist (artist name lowercase -> timestamp ms). */
  private final Map<String, Long> artistAffinityTimestamps = new ConcurrentHashMap<>();

  /** Raw, unnormalized in-game play genre mass: genre tag (lowercase) -> accumulated mass. */
  private final Map<String, Double> playGenreMass = new ConcurrentHashMap<>();

  /** Timestamps of last play genre updates (genre tag lowercase -> timestamp ms). */
  private final Map<String, Long> playGenreMassTimestamps = new ConcurrentHashMap<>();

  /**
   * Raw, unnormalized Spotify top artist genre mass: genre tag (lowercase) -> mass (replaced on
   * sync).
   */
  private final Map<String, Double> spotifyGenreMass = new ConcurrentHashMap<>();

  /** Configurable clock for time injection in tests and deterministic decay. */
  private volatile java.time.Clock clock = java.time.Clock.systemUTC();

  /**
   * Affinity half life in days (default 30 days, configurable via
   * recommendations.affinity-half-life-days).
   */
  private volatile double halfLifeDays = 30.0;

  /**
   * Least-misery penalty multiplier for party blends (default 0.5, configurable via
   * recommendations.party.misery-lambda).
   */
  private volatile double miseryLambda = 0.5;

  /** Configurable signal gains and penalties (defaults match config.yml). */
  private volatile double completionGain = 0.08;
  private volatile double playlistAddGain = 0.20;
  private volatile double likeGain = 0.25;
  private volatile double artistSkipPenalty = 0.10;
  private volatile double dislikeArtistFactor = 0.15;

  /** Configurable recent-artist monopoly window size (default 4). */
  private volatile int monopolyWindow = 4;

  /** Cached read-time normalized probability distribution (P(genre), sum = 1.0). */
  private volatile Map<String, Double> cachedGenreDistribution = null;

  /** Rolling fatigue history: newest entries at the end. */
  private final Deque<Track> completedTracks = new ArrayDeque<>();
  private final Deque<FatigueEntry> fatigueHistory = new ArrayDeque<>();

  /** Rolling recent artists (last 2 songs) to avoid artist monopolization. */
  private final Deque<String> recentArtists = new ArrayDeque<>();

  /** Disliked tracks under 7-day soft cooldown (trackId -> expireTimestamp). */
  private final Map<String, Long> dislikedTracks = new ConcurrentHashMap<>();

  /** Inverted token index and lookup cache for artist affinity (fixes F7). */
  private final Object affinityCacheLock = new Object();
  private long affinityCacheEpoch = 0L;
  private final Map<String, Double> affinityLookupCache =
      new LinkedHashMap<>(256, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Double> eldest) {
          return size() > MAX_AFFINITY_CACHE_SIZE;
        }
      };
  private volatile Map<String, List<String>> tokenIndex;

  public void invalidateAffinityCache() {
    synchronized (affinityCacheLock) {
      affinityCacheEpoch++;
      affinityLookupCache.clear();
      tokenIndex = null;
    }
  }

  /** Custom track cooldowns for skipped tracks (trackId / compositionKey -> expiry timestamp). */
  private final Map<String, Long> customTrackCooldowns = new ConcurrentHashMap<>();

  /** Tracks timestamp of last early skip per artist to penalize only on 2nd+ skip in 24h. */
  private final Map<String, Long> recentArtistEarlySkips = new ConcurrentHashMap<>();

  /** Total plays count for cold-start detection. */
  private volatile int totalPlays = 0;

  /** Adaptive exploration probability ratio (clamped between exploreMin and exploreMax). Default 0.20. */
  private volatile double exploreRatio = 0.20;

  private volatile boolean exploreAdaptive = false;
  private volatile double exploreMin = 0.05;
  private volatile double exploreMax = 0.40;
  private volatile int exploreMinOutcomes = 10;
  private boolean exploreRatioCustomized = false;
  private boolean configuredFromConfig = false;

  /** Count of meaningful outcomes in EXPLORE mode. */
  private int exploreOutcomesCount = 0;

  public synchronized double getExploreRatio() {
    return exploreRatio;
  }

  public synchronized void setExploreRatio(double exploreRatio) {
    this.exploreRatio = Math.max(exploreMin, Math.min(exploreMax, exploreRatio));
    this.exploreRatioCustomized = true;
  }

  public synchronized void setExploreAdaptive(boolean exploreAdaptive) {
    this.exploreAdaptive = exploreAdaptive;
  }

  public synchronized void setExploreMin(double exploreMin) {
    this.exploreMin = Math.max(0.0, Math.min(1.0, exploreMin));
    if (this.exploreMax < this.exploreMin) {
      this.exploreMax = this.exploreMin;
    }
    this.exploreRatio = Math.max(this.exploreMin, Math.min(this.exploreMax, this.exploreRatio));
  }

  public synchronized void setExploreMax(double exploreMax) {
    this.exploreMax = Math.max(0.0, Math.min(1.0, exploreMax));
    if (this.exploreMin > this.exploreMax) {
      this.exploreMin = this.exploreMax;
    }
    this.exploreRatio = Math.max(this.exploreMin, Math.min(this.exploreMax, this.exploreRatio));
  }

  public synchronized void setExploreMinOutcomes(int minOutcomes) {
    if (minOutcomes > 0) {
      this.exploreMinOutcomes = minOutcomes;
    }
  }

  public synchronized int getExploreOutcomesCount() {
    return exploreOutcomesCount;
  }

  public synchronized void setExploreOutcomesCount(int count) {
    this.exploreOutcomesCount = Math.max(0, count);
  }

  public synchronized void recordExploreOutcome(
      RecommendationManager.Outcome outcome, org.bukkit.configuration.ConfigurationSection config) {
    if (outcome == null) return;
    if (outcome == RecommendationManager.Outcome.AFK_OR_UNKNOWN
        || outcome == RecommendationManager.Outcome.DISCONNECTED
        || outcome == RecommendationManager.Outcome.MANUAL_STOP
        || outcome == RecommendationManager.Outcome.REPEATED
        || outcome == RecommendationManager.Outcome.REQUEUED) {
      return;
    }

    int minOutcomes =
        (config != null)
            ? readPositiveInt(
                config, "recommendations.exploration.min-outcomes", this.exploreMinOutcomes)
            : this.exploreMinOutcomes;
    double minRatio =
        (config != null)
            ? readNonNegativeDouble(config, "recommendations.exploration.min", this.exploreMin)
            : this.exploreMin;
    double maxRatio =
        (config != null)
            ? readPositiveDouble(config, "recommendations.exploration.max", this.exploreMax)
            : this.exploreMax;
    if (minRatio > maxRatio) {
      double tmp = minRatio;
      minRatio = maxRatio;
      maxRatio = tmp;
    }

    exploreOutcomesCount++;
    if (exploreOutcomesCount >= minOutcomes) {
      if (outcome == RecommendationManager.Outcome.COMPLETED) {
        this.exploreRatio = Math.min(maxRatio, this.exploreRatio + 0.01);
        this.exploreRatioCustomized = true;
      } else if (outcome == RecommendationManager.Outcome.SKIPPED_EARLY) {
        this.exploreRatio = Math.max(minRatio, this.exploreRatio - 0.01);
        this.exploreRatioCustomized = true;
      }
    }
  }

  /** Per-profile dynamic lineage learned from Spotify related artists or user sessions. */
  private final Map<String, Set<String>> dynamicLineage = new ConcurrentHashMap<>();
  private final Map<String, Map<String, Double>> dynamicLineageWeights = new ConcurrentHashMap<>();

  private static final java.util.concurrent.atomic.AtomicInteger GLOBAL_LINEAGE_VERSION =
      new java.util.concurrent.atomic.AtomicInteger(0);
  private volatile int observedGlobalLineageVersion = 0;

  /**
   * Shared dynamic artist relationships loaded from the database or external enrichers. Normalized
   * artist A -> (Normalized artist B -> strength weight 0.0-1.0)
   */
  private static final Map<String, Map<String, Double>> GLOBAL_DYNAMIC_LINEAGE =
      new ConcurrentHashMap<>();

  /**
   * Built-in knowledge graph mapping bands to solo members, spin-offs, and closely associated
   * artists. Normalized lowercase -> set of connected artist names.
   */
  private static final Map<String, Set<String>> STATIC_LINEAGE_GRAPH = new ConcurrentHashMap<>();

  // =========================================================
  // CANONICAL TITLE MATCHING & REMIX/SLOWED DEDUPLICATION
  // =========================================================

  public static boolean isSameSongOrRemix(Track a, Track b) {
    if (a == null || b == null) return false;
    if (RecordingIdentity.sameRecording(a, b)) return true;

    String compA = RecordingIdentity.compositionTitleKey(a.title(), a.artist());
    String compB = RecordingIdentity.compositionTitleKey(b.title(), b.artist());
    if (!compA.isEmpty() && compA.equals(compB)) {
      if (ArtistNames.sameArtist(a.artist(), b.artist())
          || CandidateFilter.isVersionOrLive(a.title()) || CandidateFilter.isVersionOrLive(b.title())) {
        return true;
      }
    }
    return RecordingIdentity.relatedRecording(a, b);
  }

  static {
    List<List<String>> groups =
        List.of(
            List.of(
                "one direction", "harry styles", "zayn", "niall horan", "louis tomlinson",
                "liam payne"),
            List.of(
                "the beatles", "john lennon", "paul mccartney", "george harrison", "ringo starr",
                "wings"),
            List.of("destiny's child", "beyonce", "beyoncé", "kelly rowland", "michelle williams"),
            List.of("daft punk", "thomas bangalter", "guy-manuel de homem-christo"),
            List.of("nirvana", "foo fighters", "kurt cobain", "dave grohl"),
            List.of("wham!", "george michael"),
            List.of("wham", "george michael"),
            List.of("fleetwood mac", "stevie nicks", "lindsey buckingham"),
            List.of("genesis", "phil collins", "peter gabriel"),
            List.of("black sabbath", "ozzy osbourne"),
            List.of(
                "oasis", "noel gallagher", "noel gallagher's high flying birds", "liam gallagher",
                "beady eye"),
            List.of("the police", "sting"),
            List.of("the jackson 5", "michael jackson", "janet jackson"),
            List.of("jackson 5", "michael jackson", "janet jackson"),
            List.of("the fugees", "ms. lauryn hill", "lauryn hill", "wyclef jean"),
            List.of("fugees", "ms. lauryn hill", "lauryn hill", "wyclef jean"),
            List.of("audioslave", "soundgarden", "rage against the machine", "chris cornell"),
            List.of("joy division", "new order"),
            List.of("the velvet underground", "lou reed"),
            List.of("velvet underground", "lou reed"),
            List.of("blink-182", "angels & airwaves", "+44", "box car racer", "travis barker"),
            List.of("the white stripes", "jack white", "the raconteurs", "the dead weather"),
            List.of("white stripes", "jack white", "the raconteurs", "the dead weather"),
            List.of("fifth harmony", "camila cabello", "normani"),
            List.of("simon & garfunkel", "paul simon", "art garfunkel"),
            List.of("guns n' roses", "slash", "velvet revolver"),
            List.of("creed", "alter bridge"),
            List.of("n.w.a", "dr. dre", "ice cube", "eazy-e"),
            List.of("*nsync", "justin timberlake"),
            List.of("nsync", "justin timberlake"),
            List.of("queen", "freddie mercury", "brian may"));
    for (List<String> group : groups) {
      for (int i = 0; i < group.size(); i++) {
        for (int j = i + 1; j < group.size(); j++) {
          registerGlobalLineage(group.get(i), group.get(j));
        }
      }
    }
  }

  /** Registers a global bidirectional connection between two artists (e.g. from config.yml). */
  public static void registerGlobalLineage(String artistA, String artistB) {
    if (artistA == null || artistB == null || artistA.isBlank() || artistB.isBlank()) return;
    String aNorm = artistA.toLowerCase(Locale.ROOT).trim();
    String bNorm = artistB.toLowerCase(Locale.ROOT).trim();
    if (aNorm.equals(bNorm)) return;

    STATIC_LINEAGE_GRAPH.computeIfAbsent(aNorm, k -> ConcurrentHashMap.newKeySet()).add(bNorm);
    STATIC_LINEAGE_GRAPH.computeIfAbsent(bNorm, k -> ConcurrentHashMap.newKeySet()).add(aNorm);
  }

  private volatile long lastSyncTimestamp = 0;
  private final List<PlayerTasteProfile> sourceProfiles;

  public PlayerTasteProfile(UUID playerUuid) {
    this(playerUuid, Collections.emptyList(), java.time.Clock.systemUTC());
  }

  public PlayerTasteProfile(UUID playerUuid, java.time.Clock clock) {
    this(playerUuid, Collections.emptyList(), clock);
  }

  public PlayerTasteProfile(UUID playerUuid, List<PlayerTasteProfile> sourceProfiles) {
    this(playerUuid, sourceProfiles, java.time.Clock.systemUTC());
  }

  public PlayerTasteProfile(
      UUID playerUuid, List<PlayerTasteProfile> sourceProfiles, java.time.Clock clock) {
    this.playerUuid = playerUuid;
    this.sourceProfiles =
        (sourceProfiles != null) ? List.copyOf(sourceProfiles) : Collections.emptyList();
    this.clock = (clock != null) ? clock : java.time.Clock.systemUTC();
  }

  public synchronized void setClock(java.time.Clock clock) {
    this.clock = (clock != null) ? clock : java.time.Clock.systemUTC();
    invalidateAffinityCache();
    this.cachedGenreDistribution = null;
  }

  private long currentTimeMillis() {
    java.time.Clock c = this.clock;
    return c != null ? c.millis() : System.currentTimeMillis();
  }

  public synchronized void setHalfLifeDays(double days) {
    double sanitized = (days > 0.0) ? days : 30.0;
    if (this.halfLifeDays != sanitized) {
      this.halfLifeDays = sanitized;
      invalidateAffinityCache();
      this.cachedGenreDistribution = null;
    }
  }

  public synchronized void setMiseryLambda(double lambda) {
    if (this.miseryLambda != lambda) {
      this.miseryLambda = lambda;
      invalidateAffinityCache();
    }
  }

  public synchronized double getCompletionGain() {
    return completionGain;
  }

  public synchronized void setCompletionGain(double completionGain) {
    if (completionGain >= 0.0) {
      this.completionGain = completionGain;
    }
  }

  public synchronized void setPlaylistAddGain(double playlistAddGain) {
    if (playlistAddGain >= 0.0) {
      this.playlistAddGain = playlistAddGain;
    }
  }

  public synchronized void setLikeGain(double likeGain) {
    if (likeGain >= 0.0) {
      this.likeGain = likeGain;
    }
  }

  public synchronized void setArtistSkipPenalty(double artistSkipPenalty) {
    this.artistSkipPenalty = Math.max(0.0, Math.min(1.0, artistSkipPenalty));
  }

  public synchronized void setDislikeArtistFactor(double dislikeArtistFactor) {
    this.dislikeArtistFactor = Math.max(0.0, Math.min(1.0, dislikeArtistFactor));
  }

  private void appendRecentArtist(String rawArtist) {
    if (rawArtist == null || rawArtist.isBlank()) return;
    String norm = ArtistNames.normalize(rawArtist);
    if (!norm.isEmpty() && !norm.equalsIgnoreCase("unknown")) {
      recentArtists.addLast(norm);
      while (recentArtists.size() > monopolyWindow) {
        recentArtists.removeFirst();
      }
    }
  }

  private void rebuildRecentArtistsFromFatigue() {
    recentArtists.clear();
    List<String> artists = new ArrayList<>();
    Iterator<FatigueEntry> it = fatigueHistory.descendingIterator();
    while (it.hasNext() && artists.size() < monopolyWindow) {
      FatigueEntry fe = it.next();
      if (fe != null && fe.artist() != null && !fe.artist().isBlank()) {
        String norm = ArtistNames.normalize(fe.artist());
        if (!norm.isEmpty() && !norm.equalsIgnoreCase("unknown")) {
          artists.add(norm);
        }
      }
    }
    for (int i = artists.size() - 1; i >= 0; i--) {
      recentArtists.addLast(artists.get(i));
    }
  }

  public synchronized void setMonopolyWindow(int window) {
    if (window <= 0 || this.monopolyWindow == window) return;
    this.monopolyWindow = window;
    if (!fatigueHistory.isEmpty()) {
      rebuildRecentArtistsFromFatigue();
    } else {
      while (recentArtists.size() > monopolyWindow) {
        recentArtists.removeFirst();
      }
    }
  }

  /** Applies recommendation configuration values (signals, monopoly, decay, exploration, party). */
  public synchronized void configureFromConfig(
      org.bukkit.configuration.ConfigurationSection config) {
    if (config == null) return;
    this.configuredFromConfig = true;

    setHalfLifeDays(readPositiveDouble(config, "recommendations.affinity-half-life-days", 30.0));
    setMiseryLambda(readNonNegativeDouble(config, "recommendations.party.misery-lambda", 0.5));

    setCompletionGain(
        readNonNegativeDouble(config, "recommendations.signals.completion-gain", 0.08));
    setPlaylistAddGain(
        readNonNegativeDouble(config, "recommendations.signals.playlist-add-gain", 0.20));
    setLikeGain(readNonNegativeDouble(config, "recommendations.signals.like-gain", 0.25));
    setArtistSkipPenalty(
        readNonNegativeDouble(config, "recommendations.signals.artist-skip-penalty", 0.10));
    setDislikeArtistFactor(
        readNonNegativeDouble(config, "recommendations.signals.dislike-artist-factor", 0.15));

    setMonopolyWindow(readPositiveInt(config, "recommendations.monopoly.window", 4));

    this.exploreAdaptive = config.getBoolean("recommendations.exploration.adaptive", false);
    double minR = readNonNegativeDouble(config, "recommendations.exploration.min", 0.05);
    double maxR = readPositiveDouble(config, "recommendations.exploration.max", 0.40);
    if (minR > maxR) {
      double tmp = minR;
      minR = maxR;
      maxR = tmp;
    }
    this.exploreMin = Math.max(0.0, Math.min(1.0, minR));
    this.exploreMax = Math.max(this.exploreMin, Math.min(1.0, maxR));
    this.exploreMinOutcomes =
        readPositiveInt(config, "recommendations.exploration.min-outcomes", 10);

    double configuredRatio =
        readPositiveDouble(config, "recommendations.exploration-ratio", 0.20);
    if (!this.exploreAdaptive || !this.exploreRatioCustomized) {
      this.exploreRatio = Math.max(this.exploreMin, Math.min(this.exploreMax, configuredRatio));
    } else {
      this.exploreRatio = Math.max(this.exploreMin, Math.min(this.exploreMax, this.exploreRatio));
    }
  }

  private static double readPositiveDouble(
      org.bukkit.configuration.ConfigurationSection config, String path, double def) {
    double val = config.getDouble(path, def);
    return (val > 0.0) ? val : def;
  }

  private static double readNonNegativeDouble(
      org.bukkit.configuration.ConfigurationSection config, String path, double def) {
    double val = config.getDouble(path, def);
    return !Double.isFinite(val) || val < 0.0 || (!config.contains(path) && val == 0.0) ? def : val;
  }

  private static int readPositiveInt(
      org.bukkit.configuration.ConfigurationSection config, String path, int def) {
    int val = config.getInt(path, def);
    return (val > 0) ? val : def;
  }

  public synchronized String exportAffinityTimestampsJson() {
    return GSON.toJson(artistAffinityTimestamps);
  }

  public double getEffectiveArtistAffinity(String artistNorm) {
    if (artistNorm == null || artistNorm.isBlank()) return 0.0;
    Double raw = artistAffinities.get(artistNorm);
    if (raw == null) return 0.0;
    return computeDecayedAffinity(artistNorm, raw.doubleValue());
  }

  private double computeDecayedAffinity(String artistNorm, double rawValue) {
    if (rawValue <= 0.0) return 0.0;
    long now = currentTimeMillis();
    Long ts = artistAffinityTimestamps.get(artistNorm);
    long updatedAt =
        (ts != null) ? ts.longValue() : ((lastSyncTimestamp > 0) ? lastSyncTimestamp : now);
    long deltaMs = Math.max(0L, now - updatedAt);
    double halfLifeMs = halfLifeDays * 86_400_000.0;
    if (halfLifeMs <= 0) halfLifeMs = 30.0 * 86_400_000.0;

    double decayFactor = Math.pow(2.0, -((double) deltaMs / halfLifeMs));
    double decayed = rawValue * decayFactor;
    return Math.max(0.02, decayed);
  }

  public UUID getPlayerUuid() {
    return playerUuid;
  }

  public List<PlayerTasteProfile> getSourceProfiles() {
    return sourceProfiles != null ? sourceProfiles : Collections.emptyList();
  }

  public long getLastSyncTimestamp() {
    return lastSyncTimestamp;
  }

  public void setLastSyncTimestamp(long timestamp) {
    this.lastSyncTimestamp = timestamp;
  }

  // =========================================================
  // IN-GAME SIGNAL INGESTION
  // =========================================================

  /**
   * Records stream start: adds exactly one fatigue entry and updates recentArtists (monopolyWindow).
   * No affinity changes here (fixes F11).
   */
  public synchronized void recordStart(Track track) {
    if (track == null) return;
    long now = currentTimeMillis();

    // 1. Fatigue tracking: exactly one entry per played track
    fatigueHistory.addLast(new FatigueEntry(track.id(), track.artist(), track.title(), now));
    while (fatigueHistory.size() > 50) {
      fatigueHistory.removeFirst();
    }

    // 2. Recent artists tracking (window is configurable monopolyWindow)
    appendRecentArtist(track.artist());

    totalPlays++;
  }

  public synchronized int getTotalPlays() {
    return Math.max(totalPlays, fatigueHistory.size());
  }

  public synchronized List<Track> getCompletedTracks() {
    return List.copyOf(completedTracks);
  }

  public synchronized boolean isColdStart() {
    if (sourceProfiles != null && sourceProfiles.stream().anyMatch(p -> !p.isColdStart())) return false;
    return getTotalPlays() < 5 && (spotifyGenreMass == null || spotifyGenreMass.isEmpty());
  }

  @Deprecated
  public synchronized void recordPlay(Track track) {
    recordStart(track);
  }

  /**
   * Records playback outcome and updates artist affinities with graded signals and diminishing
   * returns.
   */
  public synchronized void recordOutcome(
      Track track,
      long playedMs,
      long durationMs,
      RecommendationManager.Outcome outcome,
      org.bukkit.configuration.ConfigurationSection config) {
    if (track == null) return;
    if (defer(() -> recordOutcome(track, playedMs, durationMs, outcome, config))) return;
    double completionGain =
        config != null
            ? readNonNegativeDouble(
                config, "recommendations.signals.completion-gain", this.completionGain)
            : this.completionGain;
    double artistSkipPenalty =
        config != null
            ? readNonNegativeDouble(
                config, "recommendations.signals.artist-skip-penalty", this.artistSkipPenalty)
            : this.artistSkipPenalty;

    // Neutral non-listening outcomes
    if (outcome == RecommendationManager.Outcome.AFK_OR_UNKNOWN
        || outcome == RecommendationManager.Outcome.DISCONNECTED
        || outcome == RecommendationManager.Outcome.MANUAL_STOP) {
      return;
    }

    // Repeat / Requeue: double completion boost
    if (outcome == RecommendationManager.Outcome.REPEATED
        || outcome == RecommendationManager.Outcome.REQUEUED) {
      boostArtistDiminishing(ArtistNames.normalize(track.artist()), 2.0 * completionGain);
      return;
    }

    double ratio = (durationMs > 0) ? (double) playedMs / durationMs : 0.0;
    long now = currentTimeMillis();

    if (outcome == RecommendationManager.Outcome.COMPLETED) {
      completedTracks.addLast(track);
      while (completedTracks.size() > 50) completedTracks.removeFirst();
      // Completion >= 80%: positive gain with diminishing returns
      boostArtistDiminishing(ArtistNames.normalize(track.artist()), completionGain);
    } else if (outcome != RecommendationManager.Outcome.SKIPPED_EARLY && ratio >= 0.50) {
      // 50-80%: neutral
    } else if (outcome != RecommendationManager.Outcome.SKIPPED_EARLY && ratio >= 0.10) {
      // 10-50% played then skipped: mild negative, 6h track cooldown, no artist change
      addTrackCooldown(track, now + 6 * 3600_000L);
    } else {
      // < 10% or < 30s: strong negative on track (24h cooldown)
      addTrackCooldown(track, now + 24 * 3600_000L);

      // Artist penalized only if 2nd+ early skip in 24h
      String normArtist = ArtistNames.normalize(track.artist());
      if (!normArtist.isEmpty()) {
        long expiryCutoff = now - EARLY_SKIP_WINDOW_MS;
        recentArtistEarlySkips
            .entrySet()
            .removeIf(
                entry -> entry.getValue() == null || entry.getValue().longValue() <= expiryCutoff);
        Long lastSkip = recentArtistEarlySkips.get(normArtist);
        if (lastSkip != null && (now - lastSkip.longValue()) < EARLY_SKIP_WINDOW_MS) {
          downweightArtist(normArtist, artistSkipPenalty);
        }
        recentArtistEarlySkips.put(normArtist, now);
        while (recentArtistEarlySkips.size() > MAX_RECENT_EARLY_SKIPS) {
          String oldestKey = null;
          long oldestTs = Long.MAX_VALUE;
          for (Map.Entry<String, Long> entry : recentArtistEarlySkips.entrySet()) {
            long ts = entry.getValue() != null ? entry.getValue().longValue() : Long.MIN_VALUE;
            if (ts < oldestTs) {
              oldestTs = ts;
              oldestKey = entry.getKey();
            }
          }
          if (oldestKey == null) {
            break;
          }
          recentArtistEarlySkips.remove(oldestKey);
        }
      }
    }
  }

  @Deprecated
  public synchronized void recordSkip(Track track) {
    recordOutcome(track, 0, 0, RecommendationManager.Outcome.SKIPPED_EARLY, null);
  }

  /** Ingests a track added to a custom playlist (playlistAddGain with diminishing returns). */
  public synchronized void recordPlaylistAdd(Track track) {
    if (track == null) return;
    if (defer(() -> recordPlaylistAdd(track))) return;
    String artist = ArtistNames.normalize(track.artist());
    boostArtistDiminishing(artist, playlistAddGain);
  }

  /** Ingests an explicit thumbs-up like (likeGain with diminishing returns, clears dislike). */
  public synchronized void recordLike(Track track) {
    if (track == null) return;
    if (defer(() -> recordLike(track))) return;
    if (track.id() != null) {
      dislikedTracks.remove(track.id());
      customTrackCooldowns.remove(track.id());
    }
    customTrackCooldowns.remove(RecordingIdentity.compositionKey(track.title(), track.artist()));
    String artist = ArtistNames.normalize(track.artist());
    boostArtistDiminishing(artist, likeGain);
  }

  private void addTrackCooldown(Track track, long expiry) {
    if (track.id() != null) customTrackCooldowns.merge(track.id(), expiry, Math::max);
    String compKey = RecordingIdentity.compositionKey(track.title(), track.artist());
    if (!compKey.isEmpty()) customTrackCooldowns.merge(compKey, expiry, Math::max);
  }

  /**
   * Ingests an explicit thumbs-down dislike: applies a 7-day soft ban and downweights artist by
   * dislikeArtistFactor.
   */
  public synchronized void recordDislike(Track track) {
    if (track == null) return;
    if (defer(() -> recordDislike(track))) return;
    long expiry = currentTimeMillis() + 7L * 24 * 60 * 60 * 1000L;
    if (track.id() != null) dislikedTracks.put(track.id(), expiry);
    String compKey = RecordingIdentity.compositionKey(track.title(), track.artist());
    if (!compKey.isEmpty()) customTrackCooldowns.merge(compKey, expiry, Math::max);

    downweightArtist(ArtistNames.normalize(track.artist()), dislikeArtistFactor);
  }

  private void boostArtistDiminishing(String artist, double gain) {
    if (artist == null || artist.isBlank() || artist.equalsIgnoreCase("unknown")) return;
    long now = currentTimeMillis();
    artistAffinities.compute(
        artist,
        (k, oldVal) -> {
          double current = (oldVal != null) ? oldVal.doubleValue() : 0.20;
          double updated = current + gain * (1.0 - current);
          return Math.min(1.0, Math.max(0.01, updated));
        });
    artistAffinityTimestamps.put(artist, now);
    invalidateAffinityCache();
  }

  private void downweightArtist(String artist, double factor) {
    if (artist == null || artist.isBlank() || artist.equalsIgnoreCase("unknown")) return;
    long now = currentTimeMillis();
    artistAffinities.computeIfPresent(
        artist,
        (k, oldVal) -> {
          double ov = oldVal.doubleValue();
          return Math.max(0.01, ov * (1.0 - factor));
        });
    artistAffinityTimestamps.put(artist, now);
    invalidateAffinityCache();
  }

  // =========================================================
  // SPOTIFY CLOUD DATA INGESTION
  // =========================================================

  private void ingestArtistTier(List<String> artists, double maxWeight, long now) {
    if (artists == null) return;
    int rank = 1;
    int total = Math.max(1, artists.size());
    for (String artist : artists) {
      if (artist == null || artist.isBlank()) continue;
      String key = ArtistNames.normalize(artist);
      double weight = maxWeight * (1.0 - ((double) (rank - 1) / total) * 0.5);
      artistAffinities.merge(key, weight, Double::max);
      artistAffinityTimestamps.put(key, now);
      rank++;
    }
  }

  /**
   * Ingests top artists from Spotify API.
   *
   * @param shortTermArtists past 4 weeks (heaviest weight: 1.0)
   * @param mediumTermArtists core 6 months favorites (weight: 0.7)
   */
  public synchronized void ingestSpotifyArtists(
      List<String> shortTermArtists, List<String> mediumTermArtists) {
    long now = currentTimeMillis();
    ingestArtistTier(shortTermArtists, 1.0, now);
    ingestArtistTier(mediumTermArtists, 0.7, now);
    normalizeAffinities();
    this.lastSyncTimestamp = now;
  }

  static List<String> cleanGenreList(List<String> genres) {
    if (genres == null || genres.isEmpty()) return Collections.emptyList();
    List<String> clean = new ArrayList<>(genres.size());
    for (String g : genres) {
      if (g != null && !g.isBlank()) {
        clean.add(g.toLowerCase(Locale.ROOT).trim());
      }
    }
    return clean;
  }

  private void addGenreMass(
      Map<String, Double> target, Map<String, Long> timestamps, List<String> genres, double weight) {
    if (weight <= 0.0) return;
    List<String> clean = cleanGenreList(genres);
    if (clean.isEmpty()) return;
    double perTag = weight / clean.size();
    long now = (timestamps != null) ? currentTimeMillis() : 0L;
    for (String key : clean) {
      target.merge(key, perTag, Double::sum);
      if (timestamps != null) {
        timestamps.put(key, now);
      }
    }
    cachedGenreDistribution = null;
  }

  /**
   * Ingests micro-genres for an artist and updates the genre distribution.
   *
   * @deprecated Use {@link #ingestArtistGenres(List, double)} with explicit weight.
   */
  @Deprecated
  public synchronized void ingestArtistGenres(List<String> genres) {
    ingestArtistGenres(genres, 1.0);
  }

  /**
   * Ingests micro-genres with a given weight, distributing {@code weight / cleanGenres.size()} into
   * {@code playGenreMass} so artists with many tags do not dominate.
   */
  public synchronized void ingestArtistGenres(List<String> genres, double weight) {
    addGenreMass(playGenreMass, playGenreMassTimestamps, genres, weight);
  }

  /** Clears all Spotify genre mass in preparation for an idempotent full sync. */
  public synchronized void clearSpotifyGenreMass() {
    spotifyGenreMass.clear();
    cachedGenreDistribution = null;
  }

  /**
   * Ingests micro-genres from Spotify top artists, distributing {@code weight / cleanGenres.size()}
   * into {@code spotifyGenreMass}.
   */
  public synchronized void ingestSpotifyArtistGenres(List<String> genres, double weight) {
    addGenreMass(spotifyGenreMass, null, genres, weight);
  }

  private synchronized void normalizeAffinities() {
    if (artistAffinities.isEmpty()) return;
    double max = 0.0;
    for (double val : artistAffinities.values()) {
      if (val > max) max = val;
    }
    if (max > 1.0) {
      final double m = max;
      artistAffinities.replaceAll((k, v) -> v / m);
    }
    invalidateAffinityCache();
  }

  // =========================================================
  // SCORING QUERIES
  // =========================================================

  /**
   * Returns the read-time normalized genre distribution summing to 1.0 (or empty map). Cached until
   * the next profile genre mutation.
   */
  public Map<String, Double> getGenreDistribution() {
    Map<String, Double> cached = cachedGenreDistribution;
    if (cached != null) {
      return cached;
    }
    synchronized (this) {
      if (cachedGenreDistribution != null) {
        return cachedGenreDistribution;
      }
      Map<String, Double> combined = new HashMap<>();
      double totalSum = 0.0;
      long now = currentTimeMillis();
      double halfLifeMs = halfLifeDays * 86_400_000.0;
      if (halfLifeMs <= 0) halfLifeMs = 30.0 * 86_400_000.0;

      // Decayed playGenreMass
      for (Map.Entry<String, Double> e : playGenreMass.entrySet()) {
        Double v = e.getValue();
        if (v != null && v.doubleValue() > 0.0) {
          Long ts = playGenreMassTimestamps.get(e.getKey());
          long updatedAt =
              (ts != null) ? ts.longValue() : ((lastSyncTimestamp > 0) ? lastSyncTimestamp : now);
          long deltaMs = Math.max(0L, now - updatedAt);
          double decay = Math.pow(2.0, -((double) deltaMs / halfLifeMs));
          double decayedVal = v.doubleValue() * decay;
          if (decayedVal > 0.0) {
            combined.merge(e.getKey(), decayedVal, Double::sum);
            totalSum += decayedVal;
          }
        }
      }

      // Decayed spotifyGenreMass: decays between syncs
      long spotifyUpdatedAt = (lastSyncTimestamp > 0) ? lastSyncTimestamp : now;
      long spotifyDeltaMs = Math.max(0L, now - spotifyUpdatedAt);
      double spotifyDecay = Math.pow(2.0, -((double) spotifyDeltaMs / halfLifeMs));

      for (Map.Entry<String, Double> e : spotifyGenreMass.entrySet()) {
        Double v = e.getValue();
        if (v != null && v.doubleValue() > 0.0) {
          double decayedVal = v.doubleValue() * spotifyDecay;
          if (decayedVal > 0.0) {
            combined.merge(e.getKey(), decayedVal, Double::sum);
            totalSum += decayedVal;
          }
        }
      }

      if (totalSum <= 0.0 || combined.isEmpty()) {
        cachedGenreDistribution = Collections.emptyMap();
        return cachedGenreDistribution;
      }
      final double s = totalSum;
      Map<String, Double> normalized = new HashMap<>();
      for (Map.Entry<String, Double> e : combined.entrySet()) {
        normalized.put(e.getKey(), Double.valueOf(e.getValue().doubleValue() / s));
      }
      cachedGenreDistribution = Collections.unmodifiableMap(normalized);
      return cachedGenreDistribution;
    }
  }

  /** Registers a dynamic bidirectional connection between two artists (default strength 1.0). */
  public void registerLineage(String artistA, String artistB) {
    registerLineage(artistA, artistB, 1.0);
  }

  /**
   * Registers a dynamic bidirectional connection between two artists with an explicit relation
   * strength (0.0 to 1.0).
   */
  public synchronized void registerLineage(String artistA, String artistB, double strength) {
    if (artistA == null || artistB == null || artistA.isBlank() || artistB.isBlank()) return;
    String aNorm = ArtistNames.normalize(artistA);
    String bNorm = ArtistNames.normalize(artistB);
    if (aNorm.isEmpty() || bNorm.isEmpty() || aNorm.equals(bNorm)) return;

    if (!Double.isFinite(strength) || strength <= 0) return;
    double s = Math.min(1.0, strength);
    dynamicLineage.computeIfAbsent(aNorm, k -> ConcurrentHashMap.newKeySet()).add(bNorm);
    dynamicLineage.computeIfAbsent(bNorm, k -> ConcurrentHashMap.newKeySet()).add(aNorm);
    dynamicLineageWeights.computeIfAbsent(aNorm, k -> new ConcurrentHashMap<>()).put(bNorm, s);
    dynamicLineageWeights.computeIfAbsent(bNorm, k -> new ConcurrentHashMap<>()).put(aNorm, s);
    invalidateAffinityCache();
  }

  /** Loads dynamic artist relations from the database into the shared knowledge graph. */
  public static void loadGlobalLineage(
      List<dev.redbeastsam.vibesindev.cache.TrackCache.ArtistRelation> relations) {
    if (relations == null) return;
    for (dev.redbeastsam.vibesindev.cache.TrackCache.ArtistRelation rel : relations) {
      if (rel == null || rel.aNorm() == null || rel.bNorm() == null) continue;
      String a = ArtistNames.normalize(rel.aNorm());
      String b = ArtistNames.normalize(rel.bNorm());
      if (a.isEmpty() || b.isEmpty() || a.equals(b)) continue;
      if (!Double.isFinite(rel.weight()) || rel.weight() <= 0) continue;
      double w = Math.min(1.0, rel.weight());
      GLOBAL_DYNAMIC_LINEAGE.computeIfAbsent(a, k -> new ConcurrentHashMap<>()).put(b, w);
      GLOBAL_DYNAMIC_LINEAGE.computeIfAbsent(b, k -> new ConcurrentHashMap<>()).put(a, w);
    }
    GLOBAL_LINEAGE_VERSION.incrementAndGet();
  }

  public static void clearGlobalLineage() {
    GLOBAL_DYNAMIC_LINEAGE.clear();
    GLOBAL_LINEAGE_VERSION.incrementAndGet();
  }

  /**
   * Retrieves all associated band members, spin-offs, and related artists with their connection
   * strength.
   */
  public Map<String, Double> getConnectedArtistsWithStrengths(String artist) {
    if (artist == null || artist.isBlank()) return Collections.emptyMap();
    String norm = ArtistNames.normalize(artist);
    if (norm.isEmpty()) return Collections.emptyMap();

    Map<String, Double> result = new HashMap<>();

    // 1. Static lineage graph (default strength 1.0)
    Set<String> staticMatches = STATIC_LINEAGE_GRAPH.get(norm);
    if (staticMatches != null) {
      for (String s : staticMatches) {
        result.put(s, 1.0);
      }
    }

    // 2. Global dynamic lineage from database
    Map<String, Double> globalMatches = GLOBAL_DYNAMIC_LINEAGE.get(norm);
    if (globalMatches != null) {
      for (Map.Entry<String, Double> entry : globalMatches.entrySet()) {
        result.merge(entry.getKey(), entry.getValue(), Math::max);
      }
    }

    // 3. Profile-specific dynamic lineage
    Set<String> dynamicMatches = dynamicLineage.get(norm);
    if (dynamicMatches != null) {
      Map<String, Double> weights = dynamicLineageWeights.get(norm);
      for (String d : dynamicMatches) {
        double w = (weights != null && weights.containsKey(d)) ? weights.get(d) : 1.0;
        result.merge(d, w, Math::max);
      }
    }

    // 4. Source profiles for blends
    if (sourceProfiles != null && !sourceProfiles.isEmpty()) {
      for (PlayerTasteProfile sp : sourceProfiles) {
        Map<String, Double> spConnected = sp.getConnectedArtistsWithStrengths(artist);
        for (Map.Entry<String, Double> entry : spConnected.entrySet()) {
          result.merge(entry.getKey(), entry.getValue(), Math::max);
        }
      }
    }

    return result;
  }

  /** Retrieves all associated band members, spin-offs, and related artists for a given artist. */
  public Set<String> getConnectedArtists(String artist) {
    return Collections.unmodifiableSet(getConnectedArtistsWithStrengths(artist).keySet());
  }

  private void syncGlobalLineageVersionLocked() {
    int globalVer = GLOBAL_LINEAGE_VERSION.get();
    if (observedGlobalLineageVersion != globalVer) {
      affinityCacheEpoch++;
      affinityLookupCache.clear();
      observedGlobalLineageVersion = globalVer;
    }
  }

  /**
   * Returns the affinity score for a given artist (0.0 to 1.0).
   *
   * <p>Evaluates in 3 tiers: 1. Exact artist match (1.0x weight) 2. Substring / featuring match
   * (0.8x weight) 3. Band <-> solo lineage / related artist association (0.75x weight)
   */
  public double getArtistAffinity(String artist) {
    if (artist == null || artist.isBlank()) return 0.0;
    String key = artist.toLowerCase(Locale.ROOT).trim();
    String normKey = ArtistNames.normalize(key);

    long startEpoch;
    synchronized (affinityCacheLock) {
      syncGlobalLineageVersionLocked();
      Double cached = affinityLookupCache.get(normKey);
      if (cached != null) return cached;
      startEpoch = affinityCacheEpoch;
    }

    double result;
    // Task 3.3: Fairer party blending (least-misery) when sourceProfiles is non-empty
    // affinity = mean - lambda * stddev over members' individual affinities
    if (sourceProfiles != null && !sourceProfiles.isEmpty()) {
      int n = sourceProfiles.size();
      double sum = 0.0;
      double[] affs = new double[n];
      for (int i = 0; i < n; i++) {
        affs[i] = sourceProfiles.get(i).getArtistAffinity(artist);
        sum += affs[i];
      }
      double mean = sum / n;
      double varSum = 0.0;
      for (int i = 0; i < n; i++) {
        double diff = affs[i] - mean;
        varSum += diff * diff;
      }
      double stddev = Math.sqrt(varSum / n);
      result = Math.max(0.0, Math.min(1.0, mean - (miseryLambda * stddev)));
    } else {
      result = calculateArtistAffinity(key, normKey);
    }

    synchronized (affinityCacheLock) {
      syncGlobalLineageVersionLocked();
      if (affinityCacheEpoch == startEpoch) {
        affinityLookupCache.put(normKey, Double.valueOf(result));
      }
    }
    return result;
  }

  private double calculateArtistAffinity(String key, String normKey) {
    // 1. Exact match
    Double val = artistAffinities.get(normKey);
    if (val == null) {
      val = artistAffinities.get(key);
    }
    if (val != null) return computeDecayedAffinity(normKey, val.doubleValue());

    // 2. Token index lookup (fixes F7: O(1) candidate lookup instead of linear scan across all
    // affinities)
    double highestSub = 0.0;
    Map<String, List<String>> idx = getOrCreateTokenIndex();
    List<String> queryTokens = ArtistNames.splitTokens(normKey);
    Set<String> candidateArtists = new HashSet<>();
    for (String qToken : queryTokens) {
      if (qToken.length() >= 2) {
        List<String> matches = idx.get(qToken);
        if (matches != null) {
          candidateArtists.addAll(matches);
        }
      }
    }

    for (String cand : candidateArtists) {
      Double aff = artistAffinities.get(cand);
      if (aff != null) {
        double matchFactor = ArtistNames.exactOrCollab(normKey, cand);
        if (matchFactor > 0.0) {
          double decayedAff = computeDecayedAffinity(cand, aff.doubleValue());
          double score = decayedAff * matchFactor;
          if (score > highestSub) highestSub = score;
        }
      }
    }
    if (highestSub > 0.0) {
      return highestSub;
    }

    // 3. Lineage / Band Member / Related Artist match
    double highestLineage = 0.0;
    Map<String, Double> connected = getConnectedArtistsWithStrengths(key);
    if (!connected.isEmpty()) {
      for (Map.Entry<String, Double> entry : connected.entrySet()) {
        String rel = entry.getKey();
        double strength = entry.getValue() != null ? entry.getValue() : 1.0;
        Double relAffinity = artistAffinities.get(rel);
        if (relAffinity != null && relAffinity.doubleValue() > 0.0) {
          double decayedLineageAff = computeDecayedAffinity(rel, relAffinity.doubleValue());
          // A weak edge must not grant half of a favorite artist's affinity.
          double factor = Math.min(1.25 * strength, 0.5 + 0.25 * strength);
          double lineageScore = decayedLineageAff * factor;
          if (lineageScore > highestLineage) {
            highestLineage = lineageScore;
          }
        }
      }
    }

    return highestLineage;
  }

  private Map<String, List<String>> getOrCreateTokenIndex() {
    long startEpoch;
    synchronized (affinityCacheLock) {
      Map<String, List<String>> idx = tokenIndex;
      if (idx != null) {
        return idx;
      }
      startEpoch = affinityCacheEpoch;
    }
    Map<String, List<String>> newIdx = new HashMap<>();
    for (String affArtist : artistAffinities.keySet()) {
      for (String token : ArtistNames.splitTokens(affArtist)) {
        if (token.length() >= 2) {
          newIdx.computeIfAbsent(token, k -> new ArrayList<>()).add(affArtist);
        }
      }
    }
    synchronized (affinityCacheLock) {
      Map<String, List<String>> existing = tokenIndex;
      if (existing != null) {
        return existing;
      }
      if (affinityCacheEpoch == startEpoch) {
        tokenIndex = newIdx;
      }
      return newIdx;
    }
  }

  static double genreCosineSimilarity(
      List<String> candidateGenres, Map<String, Double> dist, boolean distAlreadyUnitNorm) {
    if (candidateGenres == null || candidateGenres.isEmpty() || dist == null || dist.isEmpty()) {
      return -1.0;
    }
    Set<String> clean = new HashSet<>(cleanGenreList(candidateGenres));
    if (clean.isEmpty()) return -1.0;

    double dot = 0.0;
    for (String g : clean) {
      Double p = dist.get(g);
      if (p != null) dot += p;
    }
    if (dot <= 0.0) return 0.0;

    double distNorm = 1.0;
    if (!distAlreadyUnitNorm) {
      double normSq = 0.0;
      for (double p : dist.values()) normSq += p * p;
      if (normSq <= 0.0) return 0.0;
      distNorm = Math.sqrt(normSq);
    }
    double cosine = dot / (Math.sqrt(clean.size()) * distNorm);
    return Math.max(0.0, Math.min(1.0, cosine));
  }

  /**
   * Calculates cosine similarity between candidate micro-genres and this profile's normalized genre
   * distribution. Returns a score between 0.0 and 1.0, or -1.0 if the candidate has no genres or
   * profile has no genres (missing feature).
   */
  public double calculateGenreCosineSimilarity(List<String> candidateGenres) {
    return genreCosineSimilarity(candidateGenres, getGenreDistribution(), false);
  }

  /**
   * Calculates cosine similarity between candidate micro-genres and this profile's genre
   * distribution. If candidate has no genre tags, returns 0.20 as backward-compatible neutral
   * prior.
   */
  public double calculateGenreMatch(List<String> candidateGenres) {
    double sim = calculateGenreCosineSimilarity(candidateGenres);
    return (sim < 0.0) ? 0.2 : sim;
  }

  private static boolean hasActiveExpiry(Map<String, Long> map, String key, long now) {
    if (key == null || key.isEmpty()) return false;
    Long expiry = map.get(key);
    if (expiry == null) return false;
    if (now < expiry) return true;
    map.remove(key);
    return false;
  }

  /**
   * Checks if a track is in the fatigue cooldown (last 20 tracks, played within last 45 minutes, or
   * disliked within 7 days).
   */
  public synchronized boolean isFatigued(Track track, int cooldownTracks, long cooldownMs) {
    if (track == null) return false;
    return isFatigued(track.id(), track.title(), track.artist(), cooldownTracks, cooldownMs);
  }

  public synchronized boolean isFatigued(
      String trackId, String title, String artist, int cooldownTracks, long cooldownMs) {
    if (trackId == null && title == null) return false;
    long now = currentTimeMillis();

    // Check 7-day dislike soft ban and custom track cooldowns (24h early skip, 6h late skip)
    String canTitle = RecordingIdentity.compositionTitleKey(title, artist);
    if (hasActiveExpiry(dislikedTracks, trackId, now)
        || hasActiveExpiry(customTrackCooldowns, trackId, now)
        || hasActiveExpiry(customTrackCooldowns, RecordingIdentity.compositionKey(title, artist), now)) {
      return true;
    }

    long cutoff = now - cooldownMs;

    int indexFromEnd = 0;
    Iterator<FatigueEntry> it = fatigueHistory.descendingIterator();
    while (it.hasNext()) {
      FatigueEntry entry = it.next();
      boolean idMatch = trackId != null && trackId.equals(entry.trackId());
      boolean titleMatch = false;
      if (!canTitle.isEmpty()) {
        String entryCan = RecordingIdentity.compositionTitleKey(entry.title(), entry.artist());
        if (canTitle.equals(entryCan)
            && (artist == null
                || entry.artist() == null
                || ArtistNames.sameArtist(artist, entry.artist()))) {
          titleMatch = true;
        }
      }

      if (idMatch || titleMatch) {
        if (indexFromEnd < cooldownTracks) {
          return true; // within last N tracks
        }
        if (entry.playedAt() >= cutoff) {
          return true; // within last 45 minutes
        }
      }
      indexFromEnd++;
      if (indexFromEnd > 50) break;
    }

    return false;
  }

  public synchronized boolean isFatigued(String trackId, int cooldownTracks, long cooldownMs) {
    return isFatigued(trackId, null, null, cooldownTracks, cooldownMs);
  }

  /** Returns the number of occurrences of this artist in the recent plays window (monopolyWindow). */
  public synchronized int getRecentArtistCount(String artist) {
    if (artist == null || artist.isBlank()) return 0;
    int count = 0;
    for (String recent : recentArtists) {
      if (ArtistNames.sameArtist(artist, recent)) {
        count++;
      }
    }
    return count;
  }

  /**
   * @deprecated Use {@link #getRecentArtistCount(String)} instead.
   */
  @Deprecated
  public synchronized boolean isRecentArtist(String artist) {
    return getRecentArtistCount(artist) > 0;
  }

  public synchronized boolean isDisliked(String trackId) {
    return hasActiveExpiry(dislikedTracks, trackId, currentTimeMillis());
  }

  // =========================================================
  // SPOTIFY BLEND (PARTY CENTROID)
  // =========================================================

  /**
   * Computes the centroid taste vector combining multiple players' profiles into a unified party
   * blend.
   */
  public static PlayerTasteProfile blend(List<PlayerTasteProfile> profiles) {
    return blend(UUID.randomUUID(), profiles);
  }

  /** Computes the centroid taste vector for a specific party ID. */
  public static PlayerTasteProfile blend(UUID partyUuid, List<PlayerTasteProfile> profiles) {
    if (profiles != null) profiles = profiles.stream().filter(java.util.Objects::nonNull).toList();
    if (profiles == null || profiles.isEmpty()) {
      return new PlayerTasteProfile(partyUuid != null ? partyUuid : UUID.randomUUID());
    }
    java.time.Clock blendClock = profiles.get(0).clock;
    int window = Math.max(1, profiles.get(0).monopolyWindow);
    PlayerTasteProfile blend =
        new PlayerTasteProfile(
            partyUuid != null ? partyUuid : UUID.randomUUID(), profiles, blendClock);
    blend.setMonopolyWindow(window);

    int n = profiles.size();
    long blendNow = blend.currentTimeMillis();

    // Read each source profile's mutable state atomically under its monitor
    Map<String, FatigueEntry> latestFatigueByComp = new java.util.HashMap<>();
    for (PlayerTasteProfile p : profiles) {
      if (p == null) continue;
      synchronized (p) {
        // 1. Blend artist affinities
        for (Map.Entry<String, Double> e : p.artistAffinities.entrySet()) {
          double effective = p.getEffectiveArtistAffinity(e.getKey());
          blend.artistAffinities.merge(e.getKey(), effective / n, Double::sum);
          blend.artistAffinityTimestamps.put(e.getKey(), blendNow);
        }

        // 2. Blend genre distributions across profiles: mean-based over normalized views
        Map<String, Double> normDist = p.getGenreDistribution();
        for (Map.Entry<String, Double> e : normDist.entrySet()) {
          blend.playGenreMass.merge(e.getKey(), e.getValue() / n, Double::sum);
        }

        // 3. Merge fatigue histories: deduplicate by composition key and sort by playedAt ascending
        for (FatigueEntry fe : p.fatigueHistory) {
          if (fe == null) continue;
          String compKey = RecordingIdentity.compositionKey(fe.title(), fe.artist());
          if (compKey.isEmpty()) {
            compKey = (fe.trackId() != null) ? fe.trackId() : (fe.artist() + ":" + fe.title());
          }
          FatigueEntry existing = latestFatigueByComp.get(compKey);
          if (existing == null || fe.playedAt() > existing.playedAt()) {
            latestFatigueByComp.put(compKey, fe);
          }
        }

        // 4. Merge dislike soft bans across all party members
        for (Map.Entry<String, Long> entry : p.dislikedTracks.entrySet()) {
          if (blendNow < entry.getValue()) {
            blend.dislikedTracks.merge(entry.getKey(), entry.getValue(), Math::max);
          }
        }

        // 5. Merge custom track cooldowns across all party members
        for (Map.Entry<String, Long> entry : p.customTrackCooldowns.entrySet()) {
          if (blendNow < entry.getValue()) {
            blend.customTrackCooldowns.merge(entry.getKey(), entry.getValue(), Math::max);
          }
        }

        // 6. Merge dynamic lineage across party members
        for (Map.Entry<String, Set<String>> entry : p.dynamicLineage.entrySet()) {
          blend
              .dynamicLineage
              .computeIfAbsent(entry.getKey(), k -> ConcurrentHashMap.newKeySet())
              .addAll(entry.getValue());
        }
        for (Map.Entry<String, Map<String, Double>> entry : p.dynamicLineageWeights.entrySet()) {
          for (Map.Entry<String, Double> wEntry : entry.getValue().entrySet()) {
            blend
                .dynamicLineageWeights
                .computeIfAbsent(entry.getKey(), k -> new ConcurrentHashMap<>())
                .merge(wEntry.getKey(), wEntry.getValue(), Math::max);
          }
        }
      }
    }

    List<FatigueEntry> sortedFatigue = new ArrayList<>(latestFatigueByComp.values());
    sortedFatigue.sort(java.util.Comparator.comparingLong(FatigueEntry::playedAt));

    // Keep last 50
    if (sortedFatigue.size() > 50) {
      sortedFatigue = sortedFatigue.subList(sortedFatigue.size() - 50, sortedFatigue.size());
    }
    for (FatigueEntry fe : sortedFatigue) {
      blend.fatigueHistory.add(fe);
    }

    // Rebuild recentArtists from the last monopolyWindow plays across the merged list
    int recentStart = Math.max(0, sortedFatigue.size() - window);
    for (int i = recentStart; i < sortedFatigue.size(); i++) {
      blend.appendRecentArtist(sortedFatigue.get(i).artist());
    }

    blend.normalizeAffinities();
    blend.cachedGenreDistribution = null;
    return blend;
  }

  // =========================================================
  // PERSISTENCE & SERIALIZATION
  // =========================================================

  public Map<String, Double> getArtistAffinities() {
    if (sourceProfiles != null && !sourceProfiles.isEmpty()) {
      Set<String> allArtists = new HashSet<>();
      for (PlayerTasteProfile sp : sourceProfiles) {
        allArtists.addAll(sp.artistAffinities.keySet());
      }
      Map<String, Double> effective = new HashMap<>();
      for (String artist : allArtists) {
        effective.put(artist, getArtistAffinity(artist));
      }
      return Collections.unmodifiableMap(effective);
    }
    Map<String, Double> effective = new HashMap<>();
    for (Map.Entry<String, Double> e : artistAffinities.entrySet()) {
      effective.put(e.getKey(), computeDecayedAffinity(e.getKey(), e.getValue().doubleValue()));
    }
    return Collections.unmodifiableMap(effective);
  }

  /** Returns the player's top artists sorted by effective affinity descending. */
  public List<String> getTopArtists(int limit) {
    Map<String, Double> affs = getArtistAffinities();
    if (affs.isEmpty()) return Collections.emptyList();
    return affs.entrySet().stream()
        .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
        .limit(limit > 0 ? limit : 50)
        .map(Map.Entry::getKey)
        .toList();
  }

  public synchronized String exportAffinitiesJson() {
    return GSON.toJson(artistAffinities);
  }

  public synchronized String exportGenresJson() {
    return GSON.toJson(getGenreDistribution());
  }

  public synchronized String exportGenreMassJson() {
    Map<String, Map<String, Double>> root = new HashMap<>();
    root.put("play", new HashMap<>(playGenreMass));
    root.put("spotify", new HashMap<>(spotifyGenreMass));
    return GSON.toJson(root);
  }

  // Preserve the existing JSON map format. Unprefixed entries are legacy explicit dislikes.
  private static final String COOLDOWN_PREFIX = "cooldown::";

  public synchronized String exportDislikesJson() {
    long now = currentTimeMillis();
    dislikedTracks.values().removeIf(expiry -> expiry <= now);
    customTrackCooldowns.values().removeIf(expiry -> expiry <= now);
    Map<String, Long> saved = new HashMap<>(dislikedTracks);
    customTrackCooldowns.forEach((key, expiry) -> saved.put(COOLDOWN_PREFIX + key, expiry));
    return GSON.toJson(saved);
  }

  /** Legacy snapshots have lists of names. Only write weights where a list loses information. */
  public synchronized String exportLineageJson() {
    Map<String, Object> saved = new HashMap<>();
    dynamicLineage.forEach((artist, names) -> {
      var weights = dynamicLineageWeights.getOrDefault(artist, Map.of());
      if (weights.values().stream().allMatch(w -> w == 1.0)) {
        saved.put(artist, names);
      } else {
        Map<String, Double> edges = new HashMap<>();
        for (String name : names) edges.put(name, weights.getOrDefault(name, 1.0));
        saved.put(artist, edges);
      }
    });
    return GSON.toJson(saved);
  }

  public synchronized void restoreFromSnapshot(
      dev.redbeastsam.vibesindev.cache.TrackCache.TasteProfileSnapshot snapshot) {
    restoreFromSnapshot(snapshot.affinities(), snapshot.genres(), snapshot.playGenreMass(),
        snapshot.spotifyGenreMass(), snapshot.dislikes(), snapshot.lineage(), snapshot.lastSync(),
        snapshot.affinityTimestamps(), snapshot.exploreRatio());
    snapshot.lineageWeights().forEach((artist, edges) ->
        dynamicLineageWeights.computeIfAbsent(artist, k -> new ConcurrentHashMap<>()).putAll(edges));
    invalidateAffinityCache();
  }

  @Deprecated
  public synchronized void restoreFromSnapshot(
      Map<String, Double> affinities,
      Map<String, Double> genres,
      Map<String, Long> dislikes,
      Map<String, Set<String>> lineage,
      long lastSync) {
    restoreFromSnapshot(affinities, genres, null, null, dislikes, lineage, lastSync, null);
  }

  @Deprecated
  public synchronized void restoreFromSnapshot(
      Map<String, Double> affinities,
      Map<String, Double> legacyGenres,
      Map<String, Double> playMass,
      Map<String, Double> spotifyMass,
      Map<String, Long> dislikes,
      Map<String, Set<String>> lineage,
      long lastSync) {
    restoreFromSnapshot(
        affinities, legacyGenres, playMass, spotifyMass, dislikes, lineage, lastSync, null);
  }

  public synchronized void restoreFromSnapshot(
      Map<String, Double> affinities,
      Map<String, Double> legacyGenres,
      Map<String, Double> playMass,
      Map<String, Double> spotifyMass,
      Map<String, Long> dislikes,
      Map<String, Set<String>> lineage,
      long lastSync,
      Map<String, Long> affinityTimestamps) {
    long now = currentTimeMillis();
    long defaultTs = (lastSync > 0) ? lastSync : now;
    if (affinities != null && !affinities.isEmpty()) {
      for (String artist : affinities.keySet()) {
        Double value = affinities.get(artist);
        if (artist == null || value == null || !Double.isFinite(value)) continue;
        artistAffinities.put(artist, value);
        Long ts = (affinityTimestamps != null) ? affinityTimestamps.get(artist) : null;
        this.artistAffinityTimestamps.put(artist, (ts != null) ? ts : defaultTs);
      }
    }
    if ((playMass != null && !playMass.isEmpty())
        || (spotifyMass != null && !spotifyMass.isEmpty())) {
      if (playMass != null) {
        playMass.forEach((genre, mass) -> playGenreMass.merge(genre, mass, Double::sum));
        for (String g : playMass.keySet()) {
          this.playGenreMassTimestamps.putIfAbsent(g, defaultTs);
        }
      }
      if (spotifyMass != null) spotifyMass.forEach(spotifyGenreMass::putIfAbsent);
    } else if (legacyGenres != null && !legacyGenres.isEmpty()) {
      legacyGenres.forEach((genre, mass) -> playGenreMass.merge(genre, mass, Double::sum));
      for (String g : legacyGenres.keySet()) {
        this.playGenreMassTimestamps.putIfAbsent(g, defaultTs);
      }
    }
    if (dislikes != null) {
      for (Map.Entry<String, Long> e : dislikes.entrySet()) {
        if (e.getValue() != null && e.getValue().longValue() > now) {
          if (e.getKey().startsWith(COOLDOWN_PREFIX)) {
            customTrackCooldowns.merge(e.getKey().substring(COOLDOWN_PREFIX.length()), e.getValue(), Math::max);
          } else {
            dislikedTracks.merge(e.getKey(), e.getValue(), Math::max);
          }
        }
      }
    }
    if (lineage != null) {
      for (Map.Entry<String, Set<String>> e : lineage.entrySet()) {
        if (e.getKey() != null && e.getValue() != null) {
          this.dynamicLineage
              .computeIfAbsent(e.getKey(), k -> ConcurrentHashMap.newKeySet())
              .addAll(e.getValue());
        }
      }
    }
    if (lastSync > lastSyncTimestamp) {
      this.lastSyncTimestamp = lastSync;
    }
    this.cachedGenreDistribution = null;
    invalidateAffinityCache();
  }

  public synchronized void restoreFromSnapshot(
      Map<String, Double> affinities,
      Map<String, Double> legacyGenres,
      Map<String, Double> playMass,
      Map<String, Double> spotifyMass,
      Map<String, Long> dislikes,
      Map<String, Set<String>> lineage,
      long lastSync,
      Map<String, Long> affinityTimestamps,
      Double exploreRatio) {
    restoreFromSnapshot(
        affinities,
        legacyGenres,
        playMass,
        spotifyMass,
        dislikes,
        lineage,
        lastSync,
        affinityTimestamps);
    if (exploreRatio != null && exploreRatio > 0.0) {
      if (this.exploreAdaptive || !this.configuredFromConfig) {
        this.exploreRatio = Math.max(this.exploreMin, Math.min(this.exploreMax, exploreRatio));
        this.exploreRatioCustomized = true;
      }
    }
  }

  public synchronized List<FatigueEntry> getFatigueHistory() {
    return new ArrayList<>(this.fatigueHistory);
  }

  public synchronized void restoreFatigue(List<FatigueEntry> recentFatigue) {
    if (recentFatigue == null || recentFatigue.isEmpty()) return;
    List<FatigueEntry> merged = new ArrayList<>(recentFatigue);
    merged.addAll(fatigueHistory);
    this.fatigueHistory.clear();
    this.recentArtists.clear();
    for (FatigueEntry fe : merged) {
      if (fe != null) {
        this.fatigueHistory.add(fe);
        while (this.fatigueHistory.size() > 50) {
          this.fatigueHistory.removeFirst();
        }
        appendRecentArtist(fe.artist());
      }
    }
  }
}
