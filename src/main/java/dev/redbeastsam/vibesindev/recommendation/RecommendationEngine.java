package dev.redbeastsam.vibesindev.recommendation;

import com.google.gson.Gson;
import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.spotify.SpotifyHttp;
import java.time.Year;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.bukkit.configuration.file.FileConfiguration;

/**
 * Intelligent recommendation engine that simulates Spotify's actual recommendation algorithm.
 *
 * <p>Implements:
 *
 * <ol>
 *   <li>The 4-Stream Candidate Funnel (Spotify Top Tracks, Micro-Genre Search, YouTube RD-Mix,
 *       Server Collaborative Filtering)
 *   <li>Multi-Objective Scoring Function with cache bonuses and Daily Mix vibe locking
 *   <li>Strict Fatigue Blacklist (last 20 tracks / 45 minutes) and artist soft decay (-70%)
 *   <li>Epsilon-Greedy Discovery Exploration ($\epsilon = 0.20$)
 * </ol>
 */
@SuppressWarnings("null")
public final class RecommendationEngine {
  private static final Random RANDOM = new Random();
  private static final Gson GSON = new Gson();
  private static final AtomicInteger THREAD_COUNTER = new AtomicInteger();
  private static final Pattern RELEASE_YEAR_PATTERN = Pattern.compile("\\b(19[5-9]\\d|20[0-2]\\d)\\b");
  private static final Pattern YOUTUBE_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{11}");
  private static final Pattern YOUTUBE_URL_ID_PATTERN =
      Pattern.compile("(?:v=|/v/|youtu\\.be/|/embed/)([A-Za-z0-9_-]{11})");

  private record EnergyBucket(double energy, List<String> keywords) {}

  private static final List<EnergyBucket> ENERGY_BUCKETS =
      List.of(
          new EnergyBucket(
              0.25,
              List.of("ambient", "classical", "lo-fi", "lofi", "chill", "piano", "drone", "new age")),
          new EnergyBucket(
              0.85,
              List.of(
                  "metal", "rock", "phonk", "dubstep", "drum and bass", "dnb",
                  "hardstyle", "edm", "techno", "trap", "drill")),
          new EnergyBucket(
              0.65,
              List.of("pop", "hip hop", "rap", "dance", "funk", "reggaeton", "electronic")),
          new EnergyBucket(
              0.45, List.of("jazz", "indie", "folk", "r&b", "soul", "acoustic")));

  private record RelaxationBase(
      int minEligible, int cooldownTracks, long cooldownMs, long minDur, long maxDur, int maxLevel) {}

  private record RelaxationParams(
      int cooldownTracks, long cooldownMs, boolean ignoreMonopoly, long minDur, long maxDur) {
    static RelaxationParams forLevel(int level, RelaxationBase base) {
      return switch (level) {
        case 1 ->
            new RelaxationParams(
                base.cooldownTracks(), base.cooldownMs() / 2, false, base.minDur(), base.maxDur());
        case 2 ->
            new RelaxationParams(
                Math.min(10, base.cooldownTracks()),
                Math.min(base.cooldownMs(), 15 * 60_000L),
                false,
                base.minDur(),
                base.maxDur());
        case 3 ->
            new RelaxationParams(
                Math.min(5, base.cooldownTracks()),
                Math.min(base.cooldownMs(), 5 * 60_000L),
                true,
                base.minDur(),
                base.maxDur());
        case 4 ->
            new RelaxationParams(
                Math.min(5, base.cooldownTracks()),
                Math.min(base.cooldownMs(), 5 * 60_000L),
                true,
                (long) (base.minDur() * 0.5),
                (long) (base.maxDur() * 1.5));
        default ->
            new RelaxationParams(
                base.cooldownTracks(), base.cooldownMs(), false, base.minDur(), base.maxDur());
      };
    }
  }

  private record MmrSelection(
      List<CandidateSelector.MmrCandidate> mmrList,
      RecommendationCandidate chosen,
      double softmaxTemp) {}

  private record CachedSearch(List<Track> tracks, long expiresAtMs) {}

  private static final long YT_DISCOVERY_CACHE_TTL_MS = 30L * 60_000L;
  private static final int YT_DISCOVERY_CACHE_MAX = 200;

  private final VibesInDevPlugin plugin;
  private final GenreResolver genreResolver;
  private final ExecutorService providerExecutor;
  private final Semaphore youtubePermit;
  private final Semaphore spotifyPermit;
  private final Map<String, CachedSearch> ytDiscoveryCache = new ConcurrentHashMap<>();

  public RecommendationEngine(VibesInDevPlugin plugin) {
    this(plugin, null);
  }

  public RecommendationEngine(VibesInDevPlugin plugin, GenreResolver genreResolver) {
    this.plugin = plugin;
    this.genreResolver = genreResolver != null ? genreResolver : new GenreResolver(plugin);
    FileConfiguration cfg = config();
    int executorThreads =
        Math.max(1, configInt(cfg, "recommendations.provider-executors.threads", 4));
    int executorQueueCapacity =
        Math.max(1, configInt(cfg, "recommendations.provider-executors.queue-capacity", 32));
    int maxPerProvider =
        Math.max(
            1,
            configInt(cfg, "recommendations.provider-executors.max-concurrent-per-provider", 2));
    this.youtubePermit = new Semaphore(maxPerProvider);
    this.spotifyPermit = new Semaphore(maxPerProvider);
    this.providerExecutor =
        new ThreadPoolExecutor(
            executorThreads,
            executorThreads,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(executorQueueCapacity),
            r -> {
              Thread t =
                  new Thread(r, "VibesMusic-RecProvider-" + THREAD_COUNTER.incrementAndGet());
              t.setDaemon(true);
              return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());
    boolean shadow = configBoolean(cfg, "recommendations.ranker.shadow", true);
    double alpha = configDouble(cfg, "recommendations.ranker.blend-alpha", 0.5);
    this.learnedRanker = new LearnedRanker(shadow, alpha);

    if (cfg != null) {
      String weightsPath = cfg.getString("recommendations.ranker.weights-file", "");
      if (weightsPath != null && !weightsPath.isBlank()) {
        java.io.File wFile = new java.io.File(weightsPath);
        if (!wFile.isAbsolute() && plugin.getDataFolder() != null) {
          wFile = new java.io.File(plugin.getDataFolder(), weightsPath);
        }
        if (wFile.exists() && wFile.isFile()) {
          this.learnedRanker.loadFromFile(wFile);
        }
      }
    }
  }

  private FileConfiguration config() {
    return plugin != null ? plugin.getConfig() : null;
  }

  private static boolean configBoolean(FileConfiguration cfg, String key, boolean def) {
    if (cfg == null) return def;
    if (cfg.contains(key)) return cfg.getBoolean(key, def);
    boolean val = cfg.getBoolean(key, def);
    return (val != def && cfg.getBoolean("__vibes_cfg_probe__", def) != def) ? def : val;
  }

  private static int configInt(FileConfiguration cfg, String key, int def) {
    if (cfg == null) return def;
    if (cfg.contains(key)) return cfg.getInt(key, def);
    int val = cfg.getInt(key, def);
    return (val == 0 && def != 0 && cfg.getInt("__vibes_cfg_probe__", def) == 0) ? def : val;
  }

  private static long configLong(FileConfiguration cfg, String key, long def) {
    if (cfg == null) return def;
    if (cfg.contains(key)) return cfg.getLong(key, def);
    long val = cfg.getLong(key, def);
    return (val == 0L && def != 0L && cfg.getLong("__vibes_cfg_probe__", def) == 0L) ? def : val;
  }

  private static double configDouble(FileConfiguration cfg, String key, double def) {
    if (cfg == null) return def;
    double val = cfg.getDouble(key, def);
    if (!Double.isFinite(val)) return def;
    if (cfg.contains(key)) return val;
    return (Double.compare(val, 0.0) == 0
            && Double.compare(def, 0.0) != 0
            && Double.compare(cfg.getDouble("__vibes_cfg_probe__", def), 0.0) == 0)
        ? def
        : val;
  }

  private static double configDoubleWithFallback(
      FileConfiguration cfg, String primaryKey, String fallbackKey, double def) {
    if (cfg == null) return def;
    if (cfg.contains(primaryKey)) return configDouble(cfg, primaryKey, def);
    if (cfg.contains(fallbackKey)) return configDouble(cfg, fallbackKey, def);
    double primaryVal = configDouble(cfg, primaryKey, def);
    return (Double.compare(primaryVal, def) != 0)
        ? primaryVal
        : configDouble(cfg, fallbackKey, def);
  }

  private static int configIntWithFallback(
      FileConfiguration cfg, String primaryKey, String fallbackKey, int def) {
    if (cfg == null) return def;
    if (cfg.contains(primaryKey)) return cfg.getInt(primaryKey, def);
    if (cfg.contains(fallbackKey)) return cfg.getInt(fallbackKey, def);
    int primaryVal = configInt(cfg, primaryKey, def);
    return (primaryVal != def) ? primaryVal : configInt(cfg, fallbackKey, def);
  }

  private static RelaxationBase readRelaxationBase(FileConfiguration cfg) {
    int minEligible = configInt(cfg, "recommendations.min-eligible", 3);
    int cooldownTracks = configInt(cfg, "recommendations.cooldown-tracks", 20);
    long cooldownMs = configLong(cfg, "recommendations.cooldown-minutes", 45) * 60_000L;
    long minDur = configLong(cfg, "recommendations.min-duration-seconds", 60);
    if (minDur <= 0) minDur = 60;
    long maxDur = configLong(cfg, "recommendations.max-duration-seconds", 600);
    if (maxDur <= 0) maxDur = 600;
    int maxLevel =
        configBoolean(cfg, "recommendations.relaxation.enabled", true)
            ? Math.max(0, Math.min(4, configInt(cfg, "recommendations.relaxation.max-level", 4)))
            : 0;
    return new RelaxationBase(minEligible, cooldownTracks, cooldownMs, minDur, maxDur, maxLevel);
  }

  private static boolean isTrackEligible(
      Track t,
      RecommendationCandidate.Source source,
      Track seed,
      PlayerTasteProfile profile,
      RelaxationParams params,
      Map<String, Integer> rejectionCounts) {
    String reason = null;
    if (profile != null && profile.isDisliked(t.id())) {
      reason = "dislike";
    } else if (seed != null && PlayerTasteProfile.isSameSongOrRemix(t, seed)) {
      reason = "seed_duplicate";
    } else if (CandidateFilter.isHardRejected(
        t.title(), t.durationSeconds(), source, params.minDur(), params.maxDur())) {
      reason = "filter_rejected";
    } else if (profile != null
        && profile.isFatigued(t, params.cooldownTracks(), params.cooldownMs())) {
      reason = "fatigue";
    }
    if (reason != null) {
      if (rejectionCounts != null) rejectionCounts.merge(reason, 1, Integer::sum);
      return false;
    }
    return true;
  }

  private static List<UUID> extractMemberUuids(PlayerTasteProfile profile) {
    List<UUID> uuids = new ArrayList<>();
    if (profile == null) return uuids;
    if (profile.getSourceProfiles() != null && !profile.getSourceProfiles().isEmpty()) {
      for (PlayerTasteProfile p : profile.getSourceProfiles()) {
        if (p != null && p.getPlayerUuid() != null) uuids.add(p.getPlayerUuid());
      }
    } else if (profile.getPlayerUuid() != null) {
      uuids.add(profile.getPlayerUuid());
    }
    return uuids;
  }

  private List<String> getCachedGenresForArtist(
      String artist, Map<String, List<String>> cache) {
    if (genreResolver == null || artist == null) return Collections.emptyList();
    String norm = ArtistNames.normalize(artist);
    if (cache != null) {
      return cache.computeIfAbsent(
          norm,
          k -> {
            List<String> g = genreResolver.getCachedGenres(artist);
            return g != null ? g : Collections.emptyList();
          });
    }
    List<String> g = genreResolver.getCachedGenres(artist);
    return g != null ? g : Collections.emptyList();
  }

  private List<RecommendationCandidate> capCandidatePool(List<RecommendationCandidate> candidates) {
    if (candidates == null || candidates.isEmpty()) {
      return candidates;
    }
    int maxTotal =
        Math.max(1, configInt(config(), "recommendations.candidate-pool.max-total", 120));
    if (candidates.size() <= maxTotal) {
      return candidates;
    }
    Map<RecommendationCandidate.Source, List<RecommendationCandidate>> bySource =
        new LinkedHashMap<>();
    for (RecommendationCandidate c : candidates) {
      if (c == null) continue;
      bySource.computeIfAbsent(c.source(), k -> new ArrayList<>()).add(c);
    }
    List<RecommendationCandidate> capped = new ArrayList<>(maxTotal);
    int idx = 0;
    while (capped.size() < maxTotal) {
      boolean addedAny = false;
      for (List<RecommendationCandidate> bucket : bySource.values()) {
        if (idx < bucket.size()) {
          capped.add(bucket.get(idx));
          addedAny = true;
          if (capped.size() >= maxTotal) {
            break;
          }
        }
      }
      if (!addedAny) {
        break;
      }
      idx++;
    }
    return capped;
  }

  static List<Track> recentArtistWindow(PlayerTasteProfile profile,
      List<RecommendationCandidate> pool, boolean adaptive) {
    if (profile == null) return List.of();
    var history = profile.getFatigueHistory();
    if (history == null || history.isEmpty()) return List.of();
    int window = 5;
    if (adaptive && history.size() > window) {
      Set<String> artists = new HashSet<>();
      for (var c : pool.subList(0, Math.min(15, pool.size()))) {
        String artist = ArtistNames.normalize(c.track().artist());
        if (!artist.isEmpty()) artists.add(artist);
      }
      // Leave room for alternatives. Small stations keep the original spacing.
      window = Math.clamp(artists.size() - 3, 5, 12);
      // A narrowed station can still have several fresh artists. Avoid recycling
      // the same few names just because the shortlist briefly became smaller.
      if (artists.size() >= 6 && window < 12 && history.size() > window) {
        for (int i = Math.max(0, history.size() - 12); i < history.size(); i++) {
          artists.removeAll(ArtistNames.tokens(history.get(i).artist()));
        }
        if (artists.size() >= 3) window = 12;
      }
    }
    List<Track> recent = new ArrayList<>();
    for (int i = Math.max(0, history.size() - window); i < history.size(); i++) {
      var entry = history.get(i);
      recent.add(new Track(entry.trackId(), entry.title(), entry.artist(), 0, ""));
    }
    return recent;
  }

  private Map<String, List<String>> buildArtistGenreMap(
      List<RecommendationCandidate> scored,
      List<Track> recentTracks,
      Map<String, List<String>> cachedByNormArtist) {
    Map<String, List<String>> artistGenreMap = new HashMap<>();
    if (genreResolver == null) {
      return artistGenreMap;
    }
    if (scored != null) {
      for (RecommendationCandidate c : scored) {
        if (c != null && c.track() != null && c.track().artist() != null) {
          String normA = ArtistNames.normalize(c.track().artist());
          artistGenreMap.computeIfAbsent(
              normA, k -> getCachedGenresForArtist(c.track().artist(), cachedByNormArtist));
        }
      }
    }
    if (recentTracks != null) {
      for (Track t : recentTracks) {
        if (t != null && t.artist() != null) {
          String normA = ArtistNames.normalize(t.artist());
          artistGenreMap.computeIfAbsent(
              normA, k -> getCachedGenresForArtist(t.artist(), cachedByNormArtist));
        }
      }
    }
    return artistGenreMap;
  }

  private final LearnedRanker learnedRanker;

  public LearnedRanker learnedRanker() {
    return learnedRanker;
  }

  public GenreResolver genreResolver() {
    return genreResolver;
  }

  private <T> CompletableFuture<List<T>> runWithPermit(
      Semaphore permit, Supplier<CompletableFuture<List<T>>> supplier) {
    if (permit == null || supplier == null) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    if (!permit.tryAcquire()) {
      return CompletableFuture.supplyAsync(
              () -> {
                try {
                  if (!permit.tryAcquire(2500L, TimeUnit.MILLISECONDS)) {
                    return null;
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return null;
                }
                return Boolean.TRUE;
              },
              providerExecutor)
          .thenCompose(
              acquired -> {
                if (acquired == null) {
                  return CompletableFuture.completedFuture(Collections.<T>emptyList());
                }
                return invokeAndRelease(permit, supplier);
              });
    }
    return invokeAndRelease(permit, supplier);
  }

  private static <T> CompletableFuture<List<T>> invokeAndRelease(
      Semaphore permit, Supplier<CompletableFuture<List<T>>> supplier) {
    try {
      CompletableFuture<List<T>> f = supplier.get();
      if (f == null) {
        permit.release();
        return CompletableFuture.completedFuture(Collections.emptyList());
      }
      return f.whenComplete((res, ex) -> permit.release());
    } catch (Throwable t) {
      permit.release();
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
  }

  public void shutdown() {
    if (providerExecutor != null && !providerExecutor.isShutdown()) {
      providerExecutor.shutdown();
      try {
        if (!providerExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
          providerExecutor.shutdownNow();
        }
      } catch (InterruptedException e) {
        providerExecutor.shutdownNow();
      }
    }
  }

  /**
   * Ranks and selects the best next track given a finishing seed track and a player's taste
   * profile.
   *
   * @param seed the currently finishing track
   * @param profile the listener's (or party's) taste profile
   * @return future resolving to the highest-scoring recommended track, or {@code null} if all fail
   */
  public CompletableFuture<List<RankedPick>> recommendNextRanked(
      Track seed, PlayerTasteProfile profile) {
    return recommendNextRanked(seed, profile, null, null);
  }

  public CompletableFuture<List<RankedPick>> recommendNextRanked(
      Track seed, PlayerTasteProfile profile, SessionContext sessionContext) {
    MinecraftContextSampler.ContextSnapshot snapshot =
        sessionContext != null ? sessionContext.getMinecraftContext() : null;
    return recommendNextRanked(seed, profile, sessionContext, snapshot);
  }

  public CompletableFuture<List<RankedPick>> recommendNextRanked(
      Track seed,
      PlayerTasteProfile profile,
      SessionContext sessionContext,
      MinecraftContextSampler.ContextSnapshot contextSnapshot) {
    if (seed == null) {
      // Task 4.4: Cold start without seed — seed from server trending filtered through Stream C
      if (plugin != null && plugin.cache() != null && plugin.ytDlp() != null) {
        return CompletableFuture.supplyAsync(
                () -> plugin.cache().getTrendingTracks(1), providerExecutor)
            .thenCompose(
                trending -> {
                  Track trendingSeed =
                      (trending != null && !trending.isEmpty()) ? trending.get(0) : null;
                  if (trendingSeed != null) {
                    return recommendNextRanked(
                        trendingSeed, profile, sessionContext, contextSnapshot);
                  }
                  return fallbackTrendingRanked(null, profile);
                });
      }
      return fallbackTrendingRanked(null, profile);
    }

    List<CompletableFuture<List<RecommendationCandidate>>> futures = new ArrayList<>();

    // Stream C: YouTube Algorithmic Radio Mix (fast, neural cluster) with seed rotation
    if (plugin != null && plugin.ytDlp() != null) {
      // Keep the explicit seed for new listeners. Use trends only as a last resort.
      futures.add(fetchYouTubeRadioCandidates(seed,
          profile == null || profile.isColdStart() ? null : sessionContext));
    }

    // Share the listener graph query between the local catalog and external discovery.
    CompletableFuture<List<String>> sharedArtists = coPlayedArtists(seed);
    if (plugin != null && plugin.cache() != null) {
      futures.add(fetchCollaborativeCandidates(seed, sharedArtists));
    }
    futures.add(fetchSpotifyCandidates(seed, profile, sharedArtists));

    // Stream E: Familiar library tracks (playlists, likes, history, cached Spotify tracks)
    if (profile != null) {
      futures.add(fetchFamiliarCandidates(seed, profile));
    }

    return gatherAndPickRanked(futures, seed, profile, sessionContext, contextSnapshot);
  }

  /**
   * Gathers candidates across parallel streams with 3 000 ms per-stream timeout and 6 000 ms total
   * deadline.
   */
  public CompletableFuture<List<RankedPick>> gatherAndPickRanked(
      List<CompletableFuture<List<RecommendationCandidate>>> streamFutures,
      Track seed,
      PlayerTasteProfile profile) {
    return gatherAndPickRanked(streamFutures, seed, profile, null, null);
  }

  public CompletableFuture<List<RankedPick>> gatherAndPickRanked(
      List<CompletableFuture<List<RecommendationCandidate>>> streamFutures,
      Track seed,
      PlayerTasteProfile profile,
      SessionContext sessionContext) {
    MinecraftContextSampler.ContextSnapshot snapshot =
        sessionContext != null ? sessionContext.getMinecraftContext() : null;
    return gatherAndPickRanked(streamFutures, seed, profile, sessionContext, snapshot);
  }

  public CompletableFuture<List<RankedPick>> gatherAndPickRanked(
      List<CompletableFuture<List<RecommendationCandidate>>> streamFutures,
      Track seed,
      PlayerTasteProfile profile,
      SessionContext sessionContext,
      MinecraftContextSampler.ContextSnapshot contextSnapshot) {
    FileConfiguration cfg = config();
    long streamTimeoutMs =
        Math.max(100L, configLong(cfg, "recommendations.stream-timeout-ms", 3000L));
    long totalTimeoutMs =
        Math.max(100L, configLong(cfg, "recommendations.total-timeout-ms", 6000L));

    List<CompletableFuture<List<RecommendationCandidate>>> guardedFutures = new ArrayList<>();
    if (streamFutures != null) {
      for (CompletableFuture<List<RecommendationCandidate>> f : streamFutures) {
        if (f != null) {
          guardedFutures.add(
              f.completeOnTimeout(Collections.emptyList(), streamTimeoutMs, TimeUnit.MILLISECONDS)
                  .exceptionally(err -> Collections.emptyList()));
        }
      }
    }

    CompletableFuture<Void> allGather =
        CompletableFuture.allOf(guardedFutures.toArray(new CompletableFuture<?>[0]))
            .completeOnTimeout(null, totalTimeoutMs, TimeUnit.MILLISECONDS);

    return allGather
        .thenApplyAsync(
            ignored -> {
              List<RecommendationCandidate> allCandidates = new ArrayList<>();
              for (CompletableFuture<List<RecommendationCandidate>> f : guardedFutures) {
                try {
                  List<RecommendationCandidate> candidates = f.getNow(Collections.emptyList());
                  if (candidates != null) {
                    allCandidates.addAll(candidates);
                  }
                } catch (Exception ignoredErr) {
                }
              }
              return capCandidatePool(allCandidates);
            },
            providerExecutor)
        .thenComposeAsync(
            candidates -> {
              // The station can still supply candidates if every provider timed out.
              List<RankedPick> picks =
                  scoreAndRankCandidates(
                      candidates, seed, profile, sessionContext, contextSnapshot);
              if (picks != null && !picks.isEmpty()) {
                return CompletableFuture.completedFuture(picks);
              }
              return fallbackTrendingRanked(seed, profile);
            },
            providerExecutor)
        .exceptionallyCompose(err -> fallbackTrendingRanked(seed, profile));
  }

  public CompletableFuture<Track> gatherAndPick(
      List<CompletableFuture<List<RecommendationCandidate>>> streamFutures,
      Track seed,
      PlayerTasteProfile profile) {
    return gatherAndPickRanked(streamFutures, seed, profile)
        .thenApply(picks -> (picks != null && !picks.isEmpty()) ? picks.get(0).track() : null);
  }

  // =========================================================
  // CANDIDATE GENERATION STREAMS
  // =========================================================

  /** Stream C: Fetches YouTube Radio Mix candidates (RD{id}) via flat-playlist. */
  private CompletableFuture<List<RecommendationCandidate>> fetchYouTubeRadioCandidates(
      Track seed, SessionContext sessionContext) {
    Track radioSeed = (sessionContext != null) ? sessionContext.getStreamCSeed(seed) : seed;
    final Track effectiveSeed = (radioSeed != null) ? radioSeed : seed;
    String ytId = extractYouTubeId(effectiveSeed);
    CompletableFuture<String> ytIdFuture =
        (ytId != null)
            ? CompletableFuture.completedFuture(ytId)
            : plugin
                .ytDlp()
                .search(effectiveSeed.artist() + " " + effectiveSeed.title())
                .thenApply(
                    resolved ->
                        (resolved != null && resolved.id() != null && !resolved.id().isBlank())
                            ? extractYouTubeId(resolved)
                            : null);

    return ytIdFuture
        .thenCompose(
            id -> {
              if (id == null) {
                return CompletableFuture.completedFuture(Collections.<Track>emptyList());
              }
              String radioUrl = "https://www.youtube.com/watch?v=" + id + "&list=RD" + id;
              return runWithPermit(
                  youtubePermit,
                  () -> plugin.ytDlp().resolveRadioMix(radioUrl, Collections.emptySet()));
            })
        .thenApply(
            tracks -> {
              List<RecommendationCandidate> result = new ArrayList<>();
              if (tracks != null) {
                int position = 0;
                for (Track raw : tracks) {
                  Track t = RecordingIdentity.radioCredit(raw, effectiveSeed);
                  if (t != null && t.id() != null && !PlayerTasteProfile.isSameSongOrRemix(t, effectiveSeed)) {
                    result.add(
                        new RecommendationCandidate(
                            t,
                            0.0,
                            RecommendationCandidate.Source.YOUTUBE_RADIO,
                            "YouTube radio",
                            plugin.cache() != null && plugin.cache().hasAudio(t.id()),
                            effectiveSeed.id(), position++));
                  }
                }
              }
              return result;
            })
        .exceptionally(err -> Collections.emptyList());
  }

  private CompletableFuture<List<String>> coPlayedArtists(Track seed) {
    if (plugin == null || plugin.cache() == null || seed == null || seed.artist() == null) {
      return CompletableFuture.completedFuture(List.of());
    }
    return CompletableFuture.supplyAsync(() -> plugin.cache().getCoPlayedArtists(seed.artist(), 5),
        providerExecutor).exceptionally(err -> List.of());
  }

  /** Stream D: Collaborative filtering from local server history. */
  private CompletableFuture<List<RecommendationCandidate>> fetchCollaborativeCandidates(
      Track seed, CompletableFuture<List<String>> sharedArtists) {
    return sharedArtists.thenApplyAsync(
            coPlayed -> {
              List<RecommendationCandidate> list = new ArrayList<>();
              for (String artist : coPlayed) {
                List<Track> cachedTracks = plugin.cache().getTracksByArtist(artist, 2);
                for (Track t : cachedTracks) {
                  list.add(
                      new RecommendationCandidate(
                          t,
                          0.0,
                          RecommendationCandidate.Source.SERVER_COLLABORATIVE,
                          "Co-played with " + seed.artist(),
                          plugin.cache().hasAudio(t.id())));
                }
              }
              return list;
            },
            providerExecutor)
        .exceptionally(err -> Collections.emptyList());
  }

  /** Stream E: Familiar library tracks (playlists, likes, history, cached Spotify tracks). */
  CompletableFuture<List<RecommendationCandidate>> fetchFamiliarCandidates(
      Track seed, PlayerTasteProfile profile) {
    if (profile == null) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }

    return CompletableFuture.supplyAsync(
            () -> {
              List<RecommendationCandidate> candidates = new ArrayList<>();
              List<UUID> memberUuids = extractMemberUuids(profile);

              int cooldownTracks =
                  (plugin != null && plugin.getConfig() != null)
                      ? plugin.getConfig().getInt("recommendations.cooldown-tracks", 20)
                      : 20;
              long cooldownMs =
                  ((plugin != null && plugin.getConfig() != null)
                          ? plugin.getConfig().getLong("recommendations.cooldown-minutes", 45)
                          : 45)
                      * 60_000L;

              List<Track> pooled = new ArrayList<>();

              for (UUID uuid : memberUuids) {
                // 1. Player's custom playlists
                if (plugin != null && plugin.playlists() != null) {
                  Map<
                          String,
                          dev.redbeastsam.vibesindev.playlist.MusicPlaylistManager.CustomPlaylist>
                      pls = plugin.playlists().getPlaylists(uuid);
                  if (pls != null) {
                    for (dev.redbeastsam.vibesindev.playlist.MusicPlaylistManager.CustomPlaylist cp :
                        pls.values()) {
                      if (cp != null && cp.tracks() != null) {
                        pooled.addAll(cp.tracks());
                      }
                    }
                  }
                }

                // 2. Liked tracks from history
                if (plugin != null && plugin.cache() != null) {
                  List<Track> liked = plugin.cache().getLikedTracksForPlayer(uuid, 50);
                  if (liked != null) pooled.addAll(liked);
                }

                // 3. Top-played tracks in player_history (last 90 days)
                if (plugin != null && plugin.cache() != null) {
                  List<Track> topPlayed =
                      plugin.cache().getTopPlayedTracksForPlayer(uuid, 50, 90L * 24 * 3600 * 1000L);
                  if (topPlayed != null) pooled.addAll(topPlayed);
                }

                // 4. Cached Spotify tracks (synced top/saved/recent)
                if (plugin != null && plugin.cache() != null) {
                  List<Track> spotifyTracks = plugin.cache().getPlayerSpotifyTracks(uuid, 100);
                  if (spotifyTracks != null) pooled.addAll(spotifyTracks);
                }
              }

              // Deduplicate across streams by canonical title + artist key & apply hard eligibility
              // filters
              Set<String> seenKeys = new HashSet<>();
              List<Track> eligible = new ArrayList<>();

              for (Track t : pooled) {
                if (t == null || t.id() == null || t.title() == null) continue;
                if (seed != null && PlayerTasteProfile.isSameSongOrRemix(t, seed)) continue;
                if (profile.isFatigued(t, cooldownTracks, cooldownMs)) continue;
                if (t.id() != null && profile.isDisliked(t.id())) continue;

                String compKey = RecordingIdentity.compositionTitleKey(t.title(), t.artist());
                String normArtist = ArtistNames.normalize(t.artist());
                String dedupeKey =
                    (!compKey.isEmpty() ? compKey : t.title().toLowerCase(Locale.ROOT))
                        + "::"
                        + normArtist;

                if (seenKeys.add(dedupeKey)) {
                  eligible.add(t);
                }
              }

              // Pre-score eligible familiar tracks by seed/profile relevance + jitter before capping
              List<String> seedGenres =
                  (seed != null && seed.artist() != null)
                      ? getCachedGenresForArtist(seed.artist(), null)
                      : Collections.emptyList();
              Map<String, Double> seedStyle = new HashMap<>();
              for (String genre : PlayerTasteProfile.cleanGenreList(seedGenres)) seedStyle.put(genre, 1.0);
              record FamiliarPreScore(Track track, double score) {}
              List<FamiliarPreScore> rankedFamiliar = new ArrayList<>(eligible.size());
              for (Track t : eligible) {
                double s = RANDOM.nextDouble() * 0.15;
                if (seed != null && ArtistNames.sameArtist(seed.artist(), t.artist())) {
                  s += 0.35;
                }
                s += 0.35 * profile.getArtistAffinity(t.artist());
                if (!seedGenres.isEmpty() && t.artist() != null) {
                  List<String> tGenres = getCachedGenresForArtist(t.artist(), null);
                  if (!tGenres.isEmpty()) {
                    double sim =
                        PlayerTasteProfile.genreCosineSimilarity(
                            tGenres, seedStyle, false);
                    if (sim > 0.0) s += 0.30 * sim;
                  }
                }
                rankedFamiliar.add(new FamiliarPreScore(t, s));
              }
              rankedFamiliar.sort((a, b) -> Double.compare(b.score(), a.score()));

              int familiarCap =
                  Math.max(0, configInt(config(), "recommendations.candidate-pool.familiar-cap", 15));
              int limit = Math.min(familiarCap, rankedFamiliar.size());
              for (int i = 0; i < limit; i++) {
                Track t = rankedFamiliar.get(i).track();
                candidates.add(
                    new RecommendationCandidate(
                        t,
                        0.0,
                        RecommendationCandidate.Source.FAMILIAR,
                        "Familiar library track",
                        plugin != null
                            && plugin.cache() != null
                            && plugin.cache().hasAudio(t.id())));
              }

              return candidates;
            },
            providerExecutor)
        .exceptionally(err -> Collections.emptyList());
  }

  /** Stream A: Local catalog + Spotify (if available) & Stream B: Spotify micro-genre search. */
  CompletableFuture<List<RecommendationCandidate>> fetchSpotifyCandidates(
      Track seed, PlayerTasteProfile profile) {
    return fetchSpotifyCandidates(seed, profile, coPlayedArtists(seed));
  }

  private CompletableFuture<List<RecommendationCandidate>> fetchSpotifyCandidates(
      Track seed, PlayerTasteProfile profile, CompletableFuture<List<String>> sharedArtists) {
    CompletableFuture<List<RecommendationCandidate>> localFuture =
        CompletableFuture.completedFuture(Collections.emptyList());
    CompletableFuture<List<RecommendationCandidate>> spotifyTopFuture =
        CompletableFuture.completedFuture(Collections.emptyList());
    CompletableFuture<List<RecommendationCandidate>> relatedDiscoveryFuture =
        CompletableFuture.completedFuture(Collections.emptyList());
    List<CompletableFuture<List<RecommendationCandidate>>> genreFutures = new ArrayList<>();

    // Stream A (1): Local catalog same-artist + artist_relations tracks (off caller thread)
    if (plugin != null && plugin.cache() != null && seed != null && seed.artist() != null) {
      localFuture =
          CompletableFuture.supplyAsync(
                  () -> {
                    List<Track> combined = new ArrayList<>();
                    List<Track> sameArtist = plugin.cache().getTracksByArtist(seed.artist(), 3);
                    if (sameArtist != null) combined.addAll(sameArtist);
                    Map<String, Double> related = new HashMap<>();
                    if (profile != null) {
                      related.putAll(profile.getConnectedArtistsWithStrengths(seed.artist()));
                    }
                    Map<String, Double> dbRel =
                        plugin.cache().getArtistRelations(ArtistNames.normalize(seed.artist()));
                    if (dbRel != null) {
                      dbRel.forEach((name, weight) -> {
                        if (name != null && weight != null && Double.isFinite(weight) && weight > 0) {
                          related.merge(name, weight, Math::max);
                        }
                      });
                    }
                    int relAdded = 0;
                    // Spend the limited catalog slots on the strongest valid relationships.
                    var ordered = related.entrySet().stream()
                        .sorted(Map.Entry.<String, Double>comparingByValue().reversed()
                            .thenComparing(Map.Entry::getKey)).toList();
                    for (var entry : ordered) {
                      String relArtist = entry.getKey();
                      if (relArtist.isBlank() || ArtistNames.sameArtist(seed.artist(), relArtist)) continue;
                      List<Track> relTracks = plugin.cache().getTracksByArtist(relArtist, 2);
                      if (relTracks != null && !relTracks.isEmpty()) {
                        combined.addAll(relTracks);
                        if (++relAdded >= 3) break;
                      }
                    }
                    return mapStreamATracks(combined, seed);
                  },
                  providerExecutor)
              .exceptionally(err -> Collections.emptyList());
    }

    // Stream A (2): Spotify artist top tracks (or YouTube related-artist discovery fallback)
    if (seed != null
        && seed.artist() != null
        && plugin != null
        && plugin.spotify() != null
        && plugin.spotify().isConfigured()) {
      String artistId = plugin.spotify().getKnownArtistId(seed.artist());
      if (artistId != null
          && plugin.spotify().isFeatureAvailable(SpotifyHttp.Feature.ARTIST_TOP_TRACKS)) {
        spotifyTopFuture =
            runWithPermit(spotifyPermit, () -> plugin.spotify().getArtistTopTracks(artistId))
                .thenApply(topTracks -> mapStreamATracks(topTracks, seed))
                .exceptionally(err -> Collections.emptyList());
      }
    }
    if (seed != null
        && seed.artist() != null
        && plugin != null
        && plugin.ytDlp() != null) {
      relatedDiscoveryFuture = sharedArtists.thenApplyAsync(
              artists -> pickDiscoveryArtistQuery(seed.artist(), profile, artists), providerExecutor)
          .thenCompose(queryArtist -> {
            if (queryArtist == null || queryArtist.isBlank()
                || ArtistNames.sameArtist(queryArtist, seed.artist())) {
              return CompletableFuture.completedFuture(Collections.<RecommendationCandidate>emptyList());
            }
            return searchYouTubeCached(queryArtist + " audio", 5)
                .thenApply(tracks -> mapYouTubeDiscoveryTracks(
                    tracks, seed, "Related artist YouTube discovery: " + queryArtist));
          })
          .exceptionally(err -> Collections.emptyList());
    }

    // Stream B: Micro-genre search (Spotify when configured, YouTube search fallback otherwise)
    if (profile != null && !profile.getGenreDistribution().isEmpty()) {
      FileConfiguration cfg = config();
      double temp = configDouble(cfg, "recommendations.genre-sample-temperature", 1.0);
      int perGenreLimit =
          Math.max(
              1,
              configIntWithFallback(
                  cfg,
                  "recommendations.candidate-pool.per-genre-limit",
                  "recommendations.per-genre-limit",
                  12));
      List<String> sampledGenres = sampleGenres(profile.getGenreDistribution(), 3, temp, RANDOM);

      if (!sampledGenres.isEmpty()) {
        boolean useSpotifyGenres =
            plugin != null
                && plugin.spotify() != null
                && plugin.spotify().isConfigured()
                && plugin.spotify().isFeatureAvailable(SpotifyHttp.Feature.GENRE_SEARCH);
        if (useSpotifyGenres) {
          for (String genre : sampledGenres) {
            genreFutures.add(
                runWithPermit(
                        spotifyPermit, () -> plugin.spotify().searchGenreTracks(genre, perGenreLimit))
                    .thenApply(
                        genreTracks -> {
                          List<RecommendationCandidate> found = new ArrayList<>();
                          if (genreTracks != null) {
                            for (Track gt : genreTracks) {
                              if (gt != null && !PlayerTasteProfile.isSameSongOrRemix(gt, seed)) {
                                found.add(
                                    new RecommendationCandidate(
                                        gt,
                                        0.0,
                                        RecommendationCandidate.Source.SPOTIFY_GENRE,
                                        "Spotify micro-genre: " + genre,
                                        plugin.cache() != null
                                            && plugin.cache().hasAudio(gt.id())));
                              }
                            }
                          }
                          return found;
                        })
                    .exceptionally(err -> Collections.emptyList()));
          }
        } else if (plugin != null && plugin.ytDlp() != null) {
          int ytLimit = Math.min(6, perGenreLimit);
          for (String genre : sampledGenres) {
            genreFutures.add(
                searchYouTubeCached(genre + " music", ytLimit)
                    .thenApply(
                        ytTracks ->
                            mapYouTubeDiscoveryTracks(
                                ytTracks, seed, "YouTube genre discovery: " + genre))
                    .exceptionally(err -> Collections.emptyList()));
          }
        }
      }
    }

    List<CompletableFuture<?>> all = new ArrayList<>(2 + genreFutures.size());
    all.add(localFuture);
    all.add(spotifyTopFuture);
    all.add(relatedDiscoveryFuture);
    all.addAll(genreFutures);

    final CompletableFuture<List<RecommendationCandidate>> finalLocal = localFuture;
    final CompletableFuture<List<RecommendationCandidate>> finalSpotifyTop = spotifyTopFuture;
    final CompletableFuture<List<RecommendationCandidate>> finalRelatedDiscovery = relatedDiscoveryFuture;

    // Return successful sources even if a sibling genre lookup stalls.
    long budget = Math.max(50L, configLong(config(), "recommendations.stream-timeout-ms", 3000L) - 100L);
    return CompletableFuture.allOf(all.toArray(new CompletableFuture<?>[0]))
        .completeOnTimeout(null, budget, TimeUnit.MILLISECONDS)
        .thenApply(
            v -> {
              List<RecommendationCandidate> merged = new ArrayList<>();
              // Local catalog always takes priority over Spotify lazy duplicates in Stream A
              for (RecommendationCandidate c : finalLocal.getNow(Collections.emptyList())) {
                addUniqueStreamACandidate(merged, c);
              }
              for (RecommendationCandidate c : finalSpotifyTop.getNow(Collections.emptyList())) {
                addUniqueStreamACandidate(merged, c);
              }
              for (RecommendationCandidate c : finalRelatedDiscovery.getNow(Collections.emptyList())) {
                addUniqueStreamACandidate(merged, c);
              }
              for (CompletableFuture<List<RecommendationCandidate>> gf : genreFutures) {
                merged.addAll(gf.getNow(Collections.emptyList()));
              }
              return merged;
            });
  }

  static Double energyTransitionMatch(Double seedEnergy, Double candidateEnergy) {
    if (seedEnergy == null || candidateEnergy == null
        || !Double.isFinite(seedEnergy) || !Double.isFinite(candidateEnergy)
        || seedEnergy < 0.0 || seedEnergy > 1.0
        || candidateEnergy < 0.0 || candidateEnergy > 1.0) return null;
    return 1.0 - Math.abs(seedEnergy - candidateEnergy);
  }

  private String pickDiscoveryArtistQuery(String seedArtist, PlayerTasteProfile profile, List<String> shared) {
    Map<String, Double> connected = new HashMap<>();
    if (profile != null && seedArtist != null) {
      connected.putAll(profile.getConnectedArtistsWithStrengths(seedArtist));
    }
    if (connected.isEmpty() && plugin != null && plugin.cache() != null && seedArtist != null) {
      Map<String, Double> rels = plugin.cache().getArtistRelations(ArtistNames.normalize(seedArtist));
      if (rels != null) rels.forEach((artist, strength) -> {
        if (artist != null && !artist.isBlank() && !ArtistNames.sameArtist(seedArtist, artist)
            && strength != null && Double.isFinite(strength) && strength > 0) {
          connected.merge(artist, strength, Math::max);
        }
      });
    }
    // A single low-confidence link should not shut out all co-listening discoveries.
    if (shared != null && connected.values().stream().noneMatch(w -> w >= 0.5)) {
      for (int i = 0; i < shared.size(); i++) connected.merge(shared.get(i), 1.0 / (i + 1), Math::max);
    }
    return chooseDiscoveryArtist(seedArtist, connected, profile, RANDOM);
  }

  static String chooseDiscoveryArtist(
      String seedArtist, Map<String, Double> connected, PlayerTasteProfile profile, Random random) {
    List<String> artists = connected.keySet().stream()
        .filter(artist -> artist != null && !artist.isBlank()
            && !ArtistNames.sameArtist(artist, seedArtist)
            && connected.get(artist) != null && Double.isFinite(connected.get(artist))
            && connected.get(artist) > 0.0)
        .sorted().toList();
    double total = 0.0;
    double[] weights = new double[artists.size()];
    for (int i = 0; i < artists.size(); i++) {
      String artist = artists.get(i);
      int recent = profile == null ? 0 : profile.getRecentArtistCount(artist);
      weights[i] = Math.min(1.0, connected.get(artist)) / (1.0 + 3.0 * recent);
      total += weights[i];
    }
    if (total <= 0.0) return seedArtist;
    double draw = random.nextDouble() * total;
    for (int i = 0; i < artists.size(); i++) {
      draw -= weights[i];
      if (draw < 0.0) return artists.get(i);
    }
    return artists.get(artists.size() - 1);
  }

  private CompletableFuture<List<Track>> searchYouTubeCached(String query, int limit) {
    if (query == null || query.isBlank() || plugin == null || plugin.ytDlp() == null) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    String key = query.toLowerCase(Locale.ROOT).trim() + "::" + limit;
    long now = System.currentTimeMillis();
    CachedSearch cached = ytDiscoveryCache.get(key);
    if (cached != null && cached.expiresAtMs() > now) {
      return CompletableFuture.completedFuture(cached.tracks());
    }
    return runWithPermit(youtubePermit, () -> plugin.ytDlp().searchTracks(query, limit))
        .thenApply(
            tracks -> {
              List<Track> safe = tracks != null ? List.copyOf(tracks) : Collections.emptyList();
              if (!safe.isEmpty()) {
                if (ytDiscoveryCache.size() >= YT_DISCOVERY_CACHE_MAX) {
                  ytDiscoveryCache.clear();
                }
                ytDiscoveryCache.put(key, new CachedSearch(safe, now + YT_DISCOVERY_CACHE_TTL_MS));
              }
              return safe;
            });
  }

  private List<RecommendationCandidate> mapYouTubeDiscoveryTracks(
      List<Track> tracks, Track seed, String reason) {
    List<RecommendationCandidate> out = new ArrayList<>();
    if (tracks == null) return out;
    boolean hasCache = plugin != null && plugin.cache() != null;
    for (Track t : tracks) {
      if (t != null && !PlayerTasteProfile.isSameSongOrRemix(t, seed)) {
        out.add(
            new RecommendationCandidate(
                t,
                0.0,
                RecommendationCandidate.Source.DISCOVERY,
                reason,
                hasCache && plugin.cache().hasAudio(t.id())));
      }
    }
    return out;
  }

  private List<RecommendationCandidate> mapStreamATracks(List<Track> tracks, Track seed) {
    List<RecommendationCandidate> out = new ArrayList<>();
    if (tracks != null) {
      boolean hasCache = plugin != null && plugin.cache() != null;
      for (Track t : tracks) {
        if (t != null && !PlayerTasteProfile.isSameSongOrRemix(t, seed)) {
          addUniqueStreamACandidate(
              out,
              new RecommendationCandidate(
                  t,
                  0.0,
                  RecommendationCandidate.Source.SPOTIFY_ARTIST_TOP,
                  "local catalog + Spotify (if available): " + seed.artist(),
                  hasCache && plugin.cache().hasAudio(t.id())));
        }
      }
    }
    return out;
  }

  private static void addUniqueStreamACandidate(
      List<RecommendationCandidate> target, RecommendationCandidate candidate) {
    if (candidate == null || candidate.track() == null) {
      return;
    }
    for (RecommendationCandidate existing : target) {
      if (existing.track() != null
          && RecordingIdentity.sameRecording(existing.track(), candidate.track())) {
        return;
      }
    }
    target.add(candidate);
  }

  /**
   * Samples up to maxCount genres without replacement, weighted by P(genre)^(1/T). If temperature
   * <= 0, falls back to argmax (top N by probability).
   */
  public static List<String> sampleGenres(
      Map<String, Double> distribution, int maxCount, double temperature, Random random) {
    if (distribution == null || distribution.isEmpty() || maxCount <= 0) {
      return Collections.emptyList();
    }
    Random rng = (random != null) ? random : RANDOM;

    if (temperature <= 0.0) {
      List<Map.Entry<String, Double>> sorted = new ArrayList<>(distribution.entrySet());
      sorted.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
      List<String> result = new ArrayList<>();
      for (int i = 0; i < Math.min(maxCount, sorted.size()); i++) {
        result.add(sorted.get(i).getKey());
      }
      return result;
    }

    Map<String, Double> pool = new HashMap<>();
    for (Map.Entry<String, Double> e : distribution.entrySet()) {
      if (e.getKey() != null
          && !e.getKey().isBlank()
          && e.getValue() != null
          && e.getValue() > 0.0) {
        double transformed = Math.pow(e.getValue(), 1.0 / temperature);
        if (transformed > 0.0 && !Double.isNaN(transformed) && !Double.isInfinite(transformed)) {
          pool.put(e.getKey(), transformed);
        }
      }
    }

    List<String> sampled = new ArrayList<>();
    while (sampled.size() < maxCount && !pool.isEmpty()) {
      double totalWeight = 0.0;
      for (double w : pool.values()) totalWeight += w;
      if (totalWeight <= 0.0) {
        String fallbackKey = pool.keySet().iterator().next();
        sampled.add(fallbackKey);
        pool.remove(fallbackKey);
        continue;
      }

      double r = rng.nextDouble() * totalWeight;
      double running = 0.0;
      String pickedKey = null;
      for (Map.Entry<String, Double> entry : pool.entrySet()) {
        running += entry.getValue();
        if (running >= r) {
          pickedKey = entry.getKey();
          break;
        }
      }
      if (pickedKey == null) {
        pickedKey = pool.keySet().iterator().next();
      }
      sampled.add(pickedKey);
      pool.remove(pickedKey);
    }
    return sampled;
  }

  /**
   * Fallback: Surfaces trending / frequently played tracks across the server using the relaxation
   * ladder.
   */
  public CompletableFuture<List<RankedPick>> fallbackTrendingRanked(
      Track seed, PlayerTasteProfile profile) {
    if (plugin == null || plugin.cache() == null) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    return CompletableFuture.supplyAsync(
        () -> {
          List<Track> trending = plugin.cache().getTrendingTracks(10);
          if (trending == null || trending.isEmpty()) {
            return Collections.emptyList();
          }

          RelaxationBase base = readRelaxationBase(config());

          List<Track> chosen = Collections.emptyList();
          int chosenLevel = 0;

          for (int level = 0; level <= base.maxLevel(); level++) {
            RelaxationParams params = RelaxationParams.forLevel(level, base);

            List<Track> levelTracks = new ArrayList<>();
            for (Track t : trending) {
              if (t == null || t.id() == null) continue;
              if (isTrackEligible(
                  t, RecommendationCandidate.Source.SERVER_TRENDING, seed, profile, params, null)) {
                levelTracks.add(t);
              }
            }

            chosen = levelTracks;
            chosenLevel = level;

            if (levelTracks.size() >= base.minEligible()) {
              break;
            }
          }

          if (chosen.isEmpty()) {
            return Collections.emptyList();
          }

          List<RankedPick> picks = new ArrayList<>();
          int count = Math.min(3, chosen.size());
          for (int i = 0; i < count; i++) {
            Track t = chosen.get(i);
            picks.add(
                new RankedPick(
                    t,
                    RecommendationMode.SIMILAR,
                    RecommendationCandidate.Source.SERVER_TRENDING,
                    "Trending server track [ladder L" + chosenLevel + "]",
                    0.50 - (i * 0.05)));
          }
          return picks;
        },
        providerExecutor);
  }

  public CompletableFuture<Track> fallbackTrending(Track seed, PlayerTasteProfile profile) {
    return fallbackTrendingRanked(seed, profile)
        .thenApply(picks -> (picks != null && !picks.isEmpty()) ? picks.get(0).track() : null);
  }

  // =========================================================
  // MULTI-OBJECTIVE RANKING MATHEMATICS
  // =========================================================

  /**
   * Evaluates every candidate against the formula: Score = 0.35 * GenreMatch + 0.30 *
   * ArtistAffinity + 0.20 * Continuity + 0.15 * Discovery - Fatigue + CacheBonus
   */
  public List<RankedPick> scoreAndRankCandidates(
      List<RecommendationCandidate> candidates, Track seed, PlayerTasteProfile profile) {
    return scoreAndRankCandidates(candidates, seed, profile, null);
  }

  public List<RankedPick> scoreAndRankCandidates(
      List<RecommendationCandidate> candidates,
      Track seed,
      PlayerTasteProfile profile,
      SessionContext sessionContext) {
    MinecraftContextSampler.ContextSnapshot snapshot =
        sessionContext != null ? sessionContext.getMinecraftContext() : null;
    return scoreAndRankCandidates(candidates, seed, profile, sessionContext, snapshot);
  }

  public List<RankedPick> scoreAndRankCandidates(
      List<RecommendationCandidate> candidates,
      Track seed,
      PlayerTasteProfile profile,
      SessionContext sessionContext,
      MinecraftContextSampler.ContextSnapshot contextSnapshot) {
    return scoreAndRankCandidatesV2(
        candidates, seed, profile, sessionContext, contextSnapshot, RANDOM);
  }

  Track scoreAndPickBest(
      List<RecommendationCandidate> candidates, Track seed, PlayerTasteProfile profile) {
    List<RankedPick> picks = scoreAndRankCandidates(candidates, seed, profile);
    return !picks.isEmpty() ? picks.get(0).track() : null;
  }

  public static RecommendationMode sampleMode(
      double familiarProb,
      double similarProb,
      double exploreProb,
      boolean allowExplore,
      Random random) {
    Random rng = (random != null) ? random : RANDOM;
    double f = Math.max(0.0, familiarProb);
    double s = Math.max(0.0, similarProb);
    double e = allowExplore ? Math.max(0.0, exploreProb) : 0.0;
    double total = f + s + e;
    if (total <= 0.0) {
      return RecommendationMode.SIMILAR;
    }
    double r = rng.nextDouble() * total;
    if (r < f) {
      return RecommendationMode.FAMILIAR;
    } else if (r < f + s) {
      return RecommendationMode.SIMILAR;
    } else {
      return RecommendationMode.EXPLORE;
    }
  }

  public static double[] getModeWeights(
      RecommendationMode mode, org.bukkit.configuration.file.FileConfiguration config) {
    if (config != null) {
      String prefix = "recommendations.mode-weights." + mode.name().toLowerCase(Locale.ROOT) + ".";
      double g = config.getDouble(prefix + "genre", -1.0);
      if (g >= 0.0) {
        return new double[] {
          g,
          config.getDouble(prefix + "artist", 0.20),
          config.getDouble(prefix + "continuity", 0.25),
          config.getDouble(prefix + "familiarity", 0.05),
          config.getDouble(prefix + "quality", 0.10),
          config.getDouble(prefix + "novelty", 0.10)
        };
      }
    }
    return switch (mode) {
      case FAMILIAR -> new double[] {0.10, 0.25, 0.15, 0.40, 0.10, 0.00};
      case SIMILAR -> new double[] {0.30, 0.20, 0.25, 0.05, 0.10, 0.10};
      case EXPLORE -> new double[] {0.20, 0.05, 0.25, 0.00, 0.15, 0.35};
    };
  }

  public static double calculateFamiliarity(
      RecommendationCandidate candidate,
      double artistAffinity,
      double genreCosine,
      boolean isLikedOrSaved,
      boolean isPreviouslyCompleted,
      boolean isSpotifyTopOrRecent) {
    return calculateFamiliarity(
        candidate,
        artistAffinity,
        genreCosine,
        isLikedOrSaved,
        isPreviouslyCompleted,
        isSpotifyTopOrRecent,
        1.00,
        0.90,
        0.80,
        0.70,
        0.40);
  }

  public static double calculateFamiliarity(
      RecommendationCandidate candidate,
      double artistAffinity,
      double genreCosine,
      boolean isLikedOrSaved,
      boolean isPreviouslyCompleted,
      boolean isSpotifyTopOrRecent,
      double likedScore,
      double completedScore,
      double spotifyTopScore,
      double frequentArtistScore,
      double familiarGenreScore) {
    if (isLikedOrSaved) {
      return likedScore;
    }
    if (isPreviouslyCompleted) {
      return completedScore;
    }
    if (isSpotifyTopOrRecent) {
      return spotifyTopScore;
    }
    if (artistAffinity >= 0.5) {
      return frequentArtistScore;
    }
    if (genreCosine >= 0.20 || (candidate != null && candidate.source() == RecommendationCandidate.Source.FAMILIAR)) {
      return familiarGenreScore;
    }
    return 0.0;
  }

  public static double calculateNovelty(double familiarity, double artistAffinity) {
    double maxKnown = Math.max(Math.max(0.0, familiarity), Math.max(0.0, artistAffinity));
    return Math.max(0.0, Math.min(1.0, 1.0 - maxKnown));
  }

  public static int extractReleaseYear(String text) {
    if (text == null || text.isBlank()) return 0;
    java.util.regex.Matcher m = RELEASE_YEAR_PATTERN.matcher(text);
    int lastMatch = 0;
    while (m.find()) {
      try {
        int y = Integer.parseInt(m.group(1));
        if (y >= 1950 && y <= 2030) {
          lastMatch = y;
        }
      } catch (NumberFormatException ignored) {
      }
    }
    return lastMatch;
  }

  public static double calculateRecentReleaseScore(int year, int referenceYear) {
    if (year < 1950 || year > referenceYear + 2) return 0.0;
    int age = Math.max(0, referenceYear - year);
    if (age <= 1) return 1.0;
    if (age <= 2) return 0.85;
    if (age <= 4) return 0.65;
    if (age <= 7) return 0.40;
    if (age <= 10) return 0.20;
    return 0.05;
  }

  public static double calculateCandidateScore(
      double genreCosine,
      boolean hasGenre,
      double artistAffinity,
      double continuity,
      double familiarity,
      double quality,
      double novelty,
      double[] weights,
      double minFeatureCoverage,
      double monopolyMultiplier,
      boolean cachedLocally,
      double cacheBonus) {
    return calculateCandidateScore(
        genreCosine,
        hasGenre,
        artistAffinity,
        continuity,
        familiarity,
        quality,
        novelty,
        0.0,
        false,
        weights,
        minFeatureCoverage,
        monopolyMultiplier,
        cachedLocally,
        cacheBonus);
  }

  public static double calculateCandidateScore(
      double genreCosine,
      boolean hasGenre,
      double artistAffinity,
      double continuity,
      double familiarity,
      double quality,
      double novelty,
      double recentRelease,
      boolean hasRecentRelease,
      double[] weights,
      double minFeatureCoverage,
      double monopolyMultiplier,
      boolean cachedLocally,
      double cacheBonus) {
    return calculateCandidateScore(
        genreCosine,
        hasGenre,
        artistAffinity,
        continuity,
        familiarity,
        quality,
        novelty,
        recentRelease,
        hasRecentRelease,
        weights,
        minFeatureCoverage,
        monopolyMultiplier,
        cachedLocally,
        cacheBonus,
        2,
        0.85);
  }

  public static double calculateCandidateScore(
      double genreCosine,
      boolean hasGenre,
      double artistAffinity,
      double continuity,
      double familiarity,
      double quality,
      double novelty,
      double recentRelease,
      boolean hasRecentRelease,
      double[] weights,
      double minFeatureCoverage,
      double monopolyMultiplier,
      boolean cachedLocally,
      double cacheBonus,
      int minFeatures,
      double confidenceFloor) {
    if (weights == null || weights.length < 6) {
      weights = new double[] {0.30, 0.20, 0.25, 0.05, 0.10, 0.10};
    }

    double availableWeight = 0.0;
    double weightedSum = 0.0;
    int availableCount = 0;

    boolean[] present = {
      hasGenre, true, true, true, true, true, hasRecentRelease && weights.length > 6
    };
    double[] values = {
      genreCosine, artistAffinity, continuity, familiarity, quality, novelty, recentRelease
    };
    for (int i = 0; i < Math.min(values.length, weights.length); i++) {
      if (present[i] && weights[i] > 0.0) {
        availableWeight += weights[i];
        weightedSum += weights[i] * Math.max(0.0, Math.min(1.0, values[i]));
        availableCount++;
      }
    }

    double totalConfiguredWeight = 0.0;
    for (double w : weights) totalConfiguredWeight += w;
    if (totalConfiguredWeight <= 0.0) totalConfiguredWeight = 1.0;
    double featureCoverage = availableWeight / totalConfiguredWeight;

    if (availableCount < Math.max(0, minFeatures) || featureCoverage < minFeatureCoverage) {
      return -1.0; // INSUFFICIENT_FEATURES
    }

    double baseScore = availableWeight > 0.0 ? (weightedSum / availableWeight) : 0.0;
    double clampedFloor = Math.max(0.0, Math.min(1.0, confidenceFloor));
    double confidence = clampedFloor + ((1.0 - clampedFloor) * featureCoverage);
    double score = baseScore * confidence;
    score *= monopolyMultiplier;
    if (cachedLocally) {
      score += cacheBonus;
    }
    return score;
  }

  public static String buildExplainabilityReason(
      RecommendationMode mode,
      RecommendationCandidate.Source source,
      double genreCosine,
      boolean hasGenre,
      double artistAffinity,
      double continuity,
      double familiarity,
      double quality,
      double novelty,
      double[] weights) {
    record Term(String name, double val) implements Comparable<Term> {
      @Override
      public int compareTo(Term o) {
        return Double.compare(o.val, this.val);
      }
    }

    String[] names = {
      "genre match",
      "artist affinity",
      "vibe continuity",
      "familiarity",
      "audio quality",
      "novelty discovery"
    };
    double[] vals = {genreCosine, artistAffinity, continuity, familiarity, quality, novelty};
    List<Term> terms = new ArrayList<>(6);
    if (weights != null) {
      for (int i = 0; i < Math.min(6, weights.length); i++) {
        if ((i > 0 || hasGenre) && weights[i] > 0.0) {
          terms.add(new Term(names[i], weights[i] * Math.max(0.0, vals[i])));
        }
      }
    }

    Collections.sort(terms);

    String top1 = !terms.isEmpty() ? terms.get(0).name() : "relevance";
    String top2 = terms.size() > 1 ? terms.get(1).name() : null;

    String termsStr = (top2 != null) ? (top1 + " & " + top2) : top1;
    return mode.name() + " mode via " + source.name() + " (" + termsStr + ")";
  }

  /** Evidence from the listener's original choice, kept separate from learned tastes. */
  private record StationEvidence(Set<String> tracks, Set<String> primaryTracks, Set<String> discoveries,
      Set<String> artists, Map<String, Double> genres) {
    double match(Track candidate, double genre) {
      double link = primaryTracks.contains(candidate.id()) ? 1.0
          : discoveries.contains(candidate.id()) ? 0.95
          : artists.contains(ArtistNames.normalize(candidate.artist())) ? 0.75
          : tracks.contains(candidate.id()) ? 0.60 : 0.0;
      if (genre < 0.0) return link > 0.0 ? link : -1.0;
      // A new artist in the original genre can match just as well as a saved radio result.
      return Math.max(genre, 0.5 * link);
    }
  }

  private StationEvidence stationEvidence(
      SessionContext.Station station, Map<String, List<String>> genreCache) {
    if (station == null) return null;
    Set<String> tracks = new HashSet<>();
    Set<String> artists = new HashSet<>();
    artists.add(ArtistNames.normalize(station.seed().artist()));
    // A lone result deep in the provider list is weaker evidence than an artist
    // represented near the top. Keep the tail available for discovery.
    Set<String> primary = new HashSet<>();
    int head = (station.radio().size() + 1) / 2;
    for (RecommendationCandidate c : station.radio()) {
      tracks.add(c.track().id());
      if (c.radioPosition() < head) {
        primary.add(c.track().id());
        artists.add(ArtistNames.normalize(c.track().artist()));
      }
    }
    artists.remove("");
    artists.remove("unknown");
    Map<String, Double> genres = new HashMap<>();
    for (String genre : PlayerTasteProfile.cleanGenreList(
        getCachedGenresForArtist(station.seed().artist(), genreCache))) {
      genres.put(genre, 1.0);
    }
    Set<String> discoveries = new HashSet<>();
    for (var c : station.discoveries()) discoveries.add(c.track().id());
    return new StationEvidence(tracks, primary, discoveries, artists, genres);
  }

  /** Use only measured tracks from this station and the candidate batch. */
  private EnergyEvidence energyEvidence(SessionContext.TransitionHistory history,
      List<CandidateEvaluation> pool,
      Map<String, TrackCache.TrackFeatures> features, Map<String, List<String>> genres) {
    Track current = history.current();
    var reference = features.get(current.id());
    var evidence = new EnergyEvidence(reference);
    for (var ev : pool) {
      Track t = ev.candidate.track();
      var measured = features.get(t.id());
      if (measured != null) {
        evidence.observe(t, measured, getCachedGenresForArtist(t.artist(), genres),
            ev.candidate.fromSeed(current));
      }
    }
    for (var entry : history.prior()) {
      Track t = entry.track();
      evidence.observeCompletion(t, features.get(t.id()), entry.genres());
    }
    return evidence;
  }

  private record CandidateEvaluation(
      RecommendationCandidate candidate,
      double genreCosine,
      boolean hasGenre,
      double artistAffinity,
      double continuity,
      double familiarity,
      double quality,
      double novelty,
      double monopolyMultiplier,
      double stationMatch, boolean artistBridge) {}

  Track scoreAndPickBestV2(
      List<RecommendationCandidate> candidates, Track seed, PlayerTasteProfile profile) {
    List<RankedPick> picks = scoreAndRankCandidatesV2(candidates, seed, profile, RANDOM);
    return !picks.isEmpty() ? picks.get(0).track() : null;
  }

  List<RankedPick> scoreAndRankCandidatesV2(
      List<RecommendationCandidate> candidates,
      Track seed,
      PlayerTasteProfile profile,
      Random random) {
    return scoreAndRankCandidatesV2(candidates, seed, profile, null, random);
  }

  List<RankedPick> scoreAndRankCandidatesV2(
      List<RecommendationCandidate> candidates,
      Track seed,
      PlayerTasteProfile profile,
      SessionContext sessionContext,
      Random random) {
    return scoreAndRankCandidatesV2(candidates, seed, profile, sessionContext, null, random);
  }

  public static Double estimateEnergyFromGenre(List<String> genres) {
    if (genres == null || genres.isEmpty()) return null;
    for (String g : genres) {
      String lower = g.toLowerCase(Locale.ROOT);
      for (EnergyBucket bucket : ENERGY_BUCKETS) {
        for (String kw : bucket.keywords()) {
          if (lower.contains(kw)) {
            return bucket.energy();
          }
        }
      }
    }
    return 0.50;
  }

  List<RankedPick> scoreAndRankCandidatesV2(
      List<RecommendationCandidate> candidates,
      Track seed,
      PlayerTasteProfile profile,
      SessionContext sessionContext,
      MinecraftContextSampler.ContextSnapshot contextSnapshot,
      Random random) {
    if (candidates == null) return List.of();
    Set<String> recentRadioIds = new HashSet<>();
    Set<String> priorRadioArtists = new HashSet<>();
    SessionContext.Station station = null;
    if (sessionContext != null && seed != null) {
      List<RecommendationCandidate> currentRadio = candidates.stream()
          .filter(c -> c != null && c.track() != null && c.fromSeed(seed)).toList();
      station = sessionContext.stationFor(seed, currentRadio);
      List<RecommendationCandidate> previous = sessionContext.relatedRadio(seed, currentRadio);
      // Prefer fresh provider metadata and don't spend the pool limit twice on one ID.
      if (station != null || !previous.isEmpty()) {
        candidates = new ArrayList<>(candidates);
        Set<String> seen = new HashSet<>();
        for (var c : candidates) {
          if (c != null && c.track() != null) seen.add(c.track().id());
        }
        if (station != null) {
          for (var c : station.radio()) {
            if (seen.add(c.track().id())) candidates.add(c);
          }
          for (var c : station.discoveries()) {
            if (seen.add(c.track().id())) candidates.add(c);
          }
        }
        for (var c : previous) {
          recentRadioIds.add(c.track().id());
          String artist = ArtistNames.normalize(c.track().artist());
          if (!artist.isEmpty() && !artist.equals("unknown")) priorRadioArtists.add(artist);
          if (seen.add(c.track().id())) candidates.add(c);
        }
      }
    }
    candidates = capCandidatePool(candidates);
    if (candidates.isEmpty()) {
      return Collections.emptyList();
    }
    long startTime = System.currentTimeMillis();
    Random rng = (random != null) ? random : RANDOM;
    FileConfiguration cfg = config();

    // Background warm candidate genres so future scoring passes hit cache
    if (genreResolver != null) {
      List<String> artists = new ArrayList<>();
      for (RecommendationCandidate c : candidates) {
        if (c.track() != null && c.track().artist() != null) {
          artists.add(c.track().artist());
        }
      }
      genreResolver.warmCandidateGenres(artists);
    }
    Map<String, List<String>> candidateGenreCache = new HashMap<>();
    StationEvidence evidence = stationEvidence(station, candidateGenreCache);
    boolean coldStart = profile == null || profile.isColdStart();
    Map<String, Double> seedGenres = new HashMap<>();
    if (seed != null && seed.artist() != null) {
      for (String genre : PlayerTasteProfile.cleanGenreList(
          getCachedGenresForArtist(seed.artist(), candidateGenreCache))) {
        seedGenres.put(genre, 1.0);
      }
      if (genreResolver != null) genreResolver.warmCandidateGenres(List.of(seed.artist()));
    }

    RelaxationBase relaxBase = readRelaxationBase(cfg);
    double cacheBonusValue = configDouble(cfg, "recommendations.cache-bonus", 0.02);
    double exploreMinContinuity =
        configDouble(cfg, "recommendations.explore-min-continuity", 0.45);
    double minFeatureCoverage =
        configDoubleWithFallback(
            cfg,
            "recommendations.feature-coverage.min-weight-coverage",
            "recommendations.min-feature-coverage",
            0.35);
    int minFeatures =
        Math.max(0, configInt(cfg, "recommendations.feature-coverage.min-features", 2));
    double confidenceFloor =
        Math.max(
            0.0,
            Math.min(
                1.0, configDouble(cfg, "recommendations.feature-coverage.confidence-floor", 0.85)));
    double famLiked = configDouble(cfg, "recommendations.familiarity.liked-track", 1.00);
    double famCompleted = configDouble(cfg, "recommendations.familiarity.completed-track", 0.90);
    double famSpotify = configDouble(cfg, "recommendations.familiarity.spotify-top-track", 0.80);
    double famArtist = configDouble(cfg, "recommendations.familiarity.frequent-artist", 0.70);
    double famGenre = configDouble(cfg, "recommendations.familiarity.familiar-genre", 0.40);

    // Sample mode
    double wFam = configDouble(cfg, "recommendations.modes.familiar", 0.30);
    double wSim = configDouble(cfg, "recommendations.modes.similar", 0.50);
    double wExp = configDouble(cfg, "recommendations.modes.explore", 0.20);

    boolean adaptiveExplore = configBoolean(cfg, "recommendations.exploration.adaptive", false);
    if (adaptiveExplore && profile != null) {
      double adaptedExp = profile.getExploreRatio();
      if (adaptedExp > 0.0) {
        wExp = adaptedExp;
        double remaining = Math.max(0.0, 1.0 - wExp);
        double baseRest = (wFam + wSim) > 0.0 ? (wFam + wSim) : 0.80;
        wFam = remaining * (wFam / baseRest);
        wSim = remaining * (wSim / baseRest);
      }
    }

    long sessionTracks = sessionContext != null ? sessionContext.completedTrackCount()
        : profile == null ? 0 : profile.getCompletedTracks().size();
    boolean allowExplore = sessionTracks >= 3 && !coldStart;
    // A few incidental plays should not pull a new session into library-only mode.
    if (coldStart && seed != null) {
      wFam = 0.0;
      wSim = 1.0;
    }
    RecommendationMode requestedMode = sampleMode(wFam, wSim, wExp, allowExplore, rng);
    RecommendationMode effectiveMode = requestedMode;

    Set<String> likedKeys = new HashSet<>();
    Set<String> spotifyKeys = new HashSet<>();
    Set<String> completedKeys = new HashSet<>();

    if (plugin != null && plugin.cache() != null && profile != null) {
      for (UUID u : extractMemberUuids(profile)) {
        addTrackKeys(plugin.cache().getLikedTracksForPlayer(u, 50), likedKeys);
        addTrackKeys(plugin.cache().getPlayerSpotifyTracks(u, 50), spotifyKeys);
      }
    }

    if (profile != null) {
      addTrackKeys(profile.getCompletedTracks(), completedKeys);
      for (PlayerTasteProfile member : profile.getSourceProfiles()) {
        addTrackKeys(member.getCompletedTracks(), completedKeys);
      }
    }

    List<String> reuploads =
        (cfg != null) ? cfg.getStringList("recommendations.reupload-channel-patterns") : null;

    List<CandidateEvaluation> chosenEligible = Collections.emptyList();
    int chosenLevel = 0;
    Map<String, Integer> rejectionCounts = new ConcurrentHashMap<>();

    for (int level = 0; level <= relaxBase.maxLevel(); level++) {
      if (level >= 4 && !chosenEligible.isEmpty()) {
        // Never relax duration guardrails if earlier relaxation levels already yielded tracks
        break;
      }
      RelaxationParams params = RelaxationParams.forLevel(level, relaxBase);

      List<CandidateEvaluation> levelEligible = new ArrayList<>();
      Set<String> seenIds = new HashSet<>();

      for (RecommendationCandidate c : candidates) {
        Track t = c.track();
        if (t == null || t.id() == null || !seenIds.add(t.id())) continue;
        if (!isTrackEligible(
            t, c.source(), seed, profile, params, level == 0 ? rejectionCounts : null)) {
          continue;
        }

        if (station != null && PlayerTasteProfile.isSameSongOrRemix(t, station.seed())) continue;
        // Artist affinity
        double artistAffinity = profile != null ? profile.getArtistAffinity(t.artist()) : 0.2;

        // Genre similarity
        List<String> candidateGenres = getCachedGenresForArtist(t.artist(), candidateGenreCache);
        boolean hasGenre = !candidateGenres.isEmpty();
        double genreCosine =
            (profile != null && hasGenre)
                ? profile.calculateGenreCosineSimilarity(candidateGenres)
                : -1.0;
        double personalMatch = genreCosine;
        double seedMatch = PlayerTasteProfile.genreCosineSimilarity(candidateGenres, seedGenres, false);
        // A seed describes this listening session. It does not prove familiarity.
        if (seedMatch >= 0.0) {
          double weight = coldStart ? 0.85 : 0.55;
          genreCosine = personalMatch < 0.0 ? seedMatch
              : seedMatch * weight + personalMatch * (1.0 - weight);
        }
        // Even eight autoplay completions must not erase the listener's original style.
        double stationGenre = evidence == null ? -1.0
            : PlayerTasteProfile.genreCosineSimilarity(candidateGenres, evidence.genres(), false);
        if (stationGenre >= 0.0) {
          genreCosine = genreCosine < 0.0 ? stationGenre : 0.45 * stationGenre + 0.55 * genreCosine;
        }
        if (genreCosine < 0.0) hasGenre = false;

        // Continuity
        double continuity;
        boolean artistBridge = false;
        double stationMatch = evidence == null ? -1.0 : evidence.match(t, stationGenre);
        int candidateYear = extractReleaseYear(t.title());
        if (sessionContext != null) {
          boolean fromRadio = c.fromSeed(seed);
          // A new artist on two consecutive related lists has independent support even
          // without tags. Don't override a known genre mismatch.
          if (stationMatch < 0.0 && fromRadio && recentRadioIds.contains(t.id())) {
            stationMatch = 0.6;
          } else if (stationMatch < 0 && fromRadio && seedMatch != 0 && artistAffinity < 0.2
              && !priorRadioArtists.isEmpty()
              && priorRadioArtists.contains(ArtistNames.normalize(t.artist()))
              && !ArtistNames.sameArtist(seed.artist(), t.artist())
              && (profile == null || profile.getRecentArtistCount(t.artist()) == 0)) {
            // Artist overlap alone is a tie breaker. Require independent style evidence
            // before it can qualify an otherwise unsupported artist for Explore.
            double sessionMatch = sessionContext.cosineSimilarity(candidateGenres);
            artistBridge = seedMatch > 0 || sessionMatch != 0;
            if (seedMatch >= 0.4 || sessionMatch >= 0.5) stationMatch = 0.55;
          }
          continuity =
              sessionContext.calculateContinuity(
                  t, candidateGenres, candidateYear, seed, profile, fromRadio, stationMatch);
        } else {
          continuity = 0.40;
          if (seed != null) {
            if (ArtistNames.sameArtist(seed.artist(), t.artist())) {
              continuity = 0.85;
            } else if (c.fromSeed(seed)) {
              continuity = 0.75;
            } else if (c.source() == RecommendationCandidate.Source.SERVER_COLLABORATIVE) {
              continuity = 0.70;
            }
          }
        }

        // Familiarity
        String compKey = RecordingIdentity.compositionKey(t.title(), t.artist());
        boolean isLiked = matchesKeySet(t.id(), compKey, likedKeys);
        boolean isSpotify = matchesKeySet(t.id(), compKey, spotifyKeys);
        boolean isCompleted = matchesKeySet(t.id(), compKey, completedKeys);
        double familiarity =
            calculateFamiliarity(
                c,
                artistAffinity,
                personalMatch,
                isLiked,
                isCompleted,
                isSpotify,
                famLiked,
                famCompleted,
                famSpotify,
                famArtist,
                famGenre);

        // Quality
        double quality =
            CandidateFilter.evaluateQuality(
                t.title(), seed != null ? seed.title() : null, t.artist(), reuploads);

        // Novelty
        double novelty = calculateNovelty(familiarity, artistAffinity);

        // Monopoly multiplier (ignored at level >= 3)
        double monopolyMultiplier =
            (!params.ignoreMonopoly() && profile != null)
                ? getMonopolyMultiplier(profile.getRecentArtistCount(t.artist()))
                : 1.0;

        levelEligible.add(
            new CandidateEvaluation(
                c,
                genreCosine,
                hasGenre,
                artistAffinity,
                continuity,
                familiarity,
                quality,
                novelty,
                monopolyMultiplier, stationMatch, artistBridge));
      }

      chosenEligible = levelEligible;
      chosenLevel = level;

      if (levelEligible.size() >= relaxBase.minEligible()) {
        break;
      }
    }

    if (chosenEligible.isEmpty()) {
      return Collections.emptyList();
    }

    List<CandidateEvaluation> familiarPool = new ArrayList<>();
    List<CandidateEvaluation> similarPool = new ArrayList<>();
    List<CandidateEvaluation> explorePool = new ArrayList<>();

    for (CandidateEvaluation eval : chosenEligible) {
      RecommendationCandidate c = eval.candidate;
      Track t = c.track();
      if (c.source() == RecommendationCandidate.Source.FAMILIAR) {
        familiarPool.add(eval);
      }
      if (eval.artistAffinity >= 0.2
          || (eval.hasGenre && eval.genreCosine >= 0.4)
          || c.source() == RecommendationCandidate.Source.SPOTIFY_GENRE
          || c.source() == RecommendationCandidate.Source.YOUTUBE_RADIO
          || c.source() == RecommendationCandidate.Source.SERVER_COLLABORATIVE
          || c.source() == RecommendationCandidate.Source.DISCOVERY) {
        similarPool.add(eval);
      }
      if (eval.artistAffinity < 0.2
          && eval.continuity >= exploreMinContinuity
          && (profile == null || profile.getRecentArtistCount(t.artist()) == 0)) {
        explorePool.add(eval);
      }
    }

    Map<String, String> fallbacks = new LinkedHashMap<>();
    fallbacks.put("FAMILIAR", !familiarPool.isEmpty() ? "FAMILIAR" : "SIMILAR");
    fallbacks.put("SIMILAR", "SIMILAR");
    fallbacks.put("EXPLORE", (allowExplore && !explorePool.isEmpty()) ? "EXPLORE" : "SIMILAR");

    List<CandidateEvaluation> activePool;
    if (effectiveMode == RecommendationMode.FAMILIAR) {
      if (!familiarPool.isEmpty()) {
        activePool = familiarPool;
      } else {
        effectiveMode = RecommendationMode.SIMILAR;
        activePool = !similarPool.isEmpty() ? similarPool : chosenEligible;
      }
    } else if (effectiveMode == RecommendationMode.EXPLORE) {
      if (!explorePool.isEmpty()) {
        activePool = explorePool;
      } else {
        effectiveMode = RecommendationMode.SIMILAR;
        activePool = !similarPool.isEmpty() ? similarPool : chosenEligible;
      }
    } else {
      activePool = !similarPool.isEmpty() ? similarPool : chosenEligible;
    }

    // Allow a detour, but don't build an unlimited chain from one weak link.
    // Returning can mean an unseen track by a related artist or a new genre match.
    if (evidence != null && !evidence.primaryTracks().contains(seed.id())
        && effectiveMode != RecommendationMode.FAMILIAR) {
      List<CandidateEvaluation> connected = activePool.stream()
          .filter(ev -> ev.stationMatch >= 0.70 && ev.quality >= 0.8)
          .toList();
      if (connected.stream()
          .map(ev -> ArtistNames.normalize(ev.candidate.track().artist()))
          .filter(artist -> !artist.isEmpty() && !artist.equals("unknown"))
          .distinct().limit(2).count() >= 2) {
        activePool = connected;
      }
    }

    // Suppress mismatched alternate versions only with enough credible studio options.
    // If a listener chooses a live/acoustic/remix seed, matching versions stay eligible.
    if (seed != null && !CandidateFilter.isVersionOrLive(seed.title())
        && activePool.stream().filter(ev -> ev.quality >= 0.8 && (ev.candidate.fromSeed(seed)
            || (ev.hasGenre && ev.genreCosine >= 0.4))).limit(3).count() >= 3) {
      activePool = activePool.stream()
          .filter(ev -> !CandidateFilter.isVersionOrLive(ev.candidate.track().title())).toList();
    }

    // Prefer a change of artist when the same radio has credible alternatives.
    // Keep same-artist picks available for sparse pools and low-confidence matches.
    if (seed != null && effectiveMode == RecommendationMode.SIMILAR) {
      long alternatives = activePool.stream().filter(ev ->
          (ev.candidate.fromSeed(seed) || ev.stationMatch >= 0.7
              || recentRadioIds.contains(ev.candidate.track().id()))
              && ev.quality >= 0.8
              && (!ev.hasGenre || seedGenres.isEmpty() || ev.genreCosine > 0.0)
              && !ArtistNames.sameArtist(ev.candidate.track().artist(), seed.artist())).count();
      if (alternatives >= 2) {
        activePool = activePool.stream()
            .filter(ev -> !ArtistNames.sameArtist(ev.candidate.track().artist(), seed.artist()))
            .toList();
      }
    }

    // Aggregate configured probability mass of all requested modes that route to effectiveMode
    double effectiveModeProbability = 0.0;
    for (Map.Entry<String, String> entry : fallbacks.entrySet()) {
      if (entry.getValue().equals(effectiveMode.name())) {
        if ("FAMILIAR".equals(entry.getKey())) effectiveModeProbability += wFam;
        else if ("SIMILAR".equals(entry.getKey())) effectiveModeProbability += wSim;
        else if ("EXPLORE".equals(entry.getKey()))
          effectiveModeProbability += (allowExplore ? wExp : 0.0);
      }
    }
    double totalModeMass = wFam + wSim + (allowExplore ? wExp : 0.0);
    if (totalModeMass > 0.0) {
      effectiveModeProbability /= totalModeMass;
    } else {
      effectiveModeProbability = 1.0;
    }

    double[] weights = getModeWeights(effectiveMode, cfg);

    boolean allowLearnedBlend = false;
    if (learnedRanker != null && learnedRanker.isLoaded() && !learnedRanker.isShadowMode()) {
      int minLabeledOutcomes =
          Math.max(0, configInt(cfg, "recommendations.ranker.min-labeled-outcomes", 2000));
      if (minLabeledOutcomes <= 0 || plugin == null || plugin.cache() == null) {
        allowLearnedBlend = true;
      } else {
        int statsWindowDays =
            Math.max(1, configInt(cfg, "recommendations.telemetry.retention-days", 30));
        TrackCache.TelemetryStats stats = plugin.cache().getRecommendationStats(statsWindowDays);
        allowLearnedBlend = (stats != null && stats.totalOutcomes() >= minLabeledOutcomes);
      }
    }

    boolean contextEnabled = configBoolean(cfg, "recommendations.context.enabled", false);
    double contextWeight =
        Math.clamp(configDouble(cfg, "recommendations.context.weight", 0.08), 0.0, 0.10);
    double coldRadioWeight = Math.max(0.0, Math.min(0.20,
        configDouble(cfg, "recommendations.cold-start-radio-weight", 0.12)));
    double transitionWeight = Math.max(0.0, Math.min(0.15,
        configDouble(cfg, "recommendations.energy-transition-weight", 0.08)));

    double tempoWeight = Math.clamp(
        configDouble(cfg, "recommendations.tempo-transition-weight", 0.10), 0.0, 0.15);
    double moodWeight = Math.clamp(
        configDouble(cfg, "recommendations.mood-transition-weight", 0.06), 0.0, 0.15);
    Mood seedMood = moodWeight > 0 && seed != null ? Mood.from(seed.title(), seedGenres.keySet()) : null;
    boolean transitions = transitionWeight > 0.0 || tempoWeight > 0.0 || moodWeight > 0.0;
    boolean inferEnergy = transitionWeight > 0
        && configBoolean(cfg, "recommendations.estimate-unmeasured-energy", true);
    var history = transitions && seed != null && sessionContext != null
        ? sessionContext.transitionHistory(seed)
        : new SessionContext.TransitionHistory(transitions ? seed : null, List.of());
    List<String> window = history.ids(false);
    // The original song eventually leaves both rolling windows. Fetch it in the same batch
    // once it no longer contributes to the three-track transition comparison.
    double stationWeight = station != null && history.prior().size() >= 3 && transitionWeight > 0
        ? Math.clamp(configDouble(cfg, "recommendations.station-energy-weight", 0.12), 0, 0.15)
        : 0;
    String originId = stationWeight > 0 ? station.seed().id() : null;
    Map<String, TrackCache.TrackFeatures> batchFeatures = Collections.emptyMap();
    if ((contextEnabled || transitions)
        && plugin != null && plugin.cache() != null && !activePool.isEmpty()) {
      List<String> ids = new ArrayList<>(activePool.size());
      ids.addAll(inferEnergy ? history.ids(true) : window);
      if (originId != null && !ids.contains(originId)) ids.add(originId);
      for (CandidateEvaluation ev : activePool) {
        if (ev.candidate.track() != null && ev.candidate.track().id() != null) {
          ids.add(ev.candidate.track().id());
        }
      }
      if (!ids.isEmpty()) {
        Map<String, TrackCache.TrackFeatures> loaded = plugin.cache().getTrackFeaturesBatch(ids);
        if (loaded != null) {
          batchFeatures = loaded;
        }
      }
    }
    var currentFeatures = window.isEmpty() ? null : batchFeatures.get(window.getFirst());
    var originFeatures = originId == null ? null : batchFeatures.get(originId);
    boolean measuredSeed = transitionWeight > 0 && AudioTransition.hasEnergy(currentFeatures);
    boolean measuredPool = measuredSeed;
    if (measuredSeed) {
      for (var ev : activePool) {
        if (!AudioTransition.hasEnergy(batchFeatures.get(ev.candidate.track().id()))) {
          measuredPool = false;
          break;
        }
      }
    }
    EnergyEvidence energyEvidence = inferEnergy && measuredSeed && !measuredPool
        ? energyEvidence(history, activePool, batchFeatures, candidateGenreCache) : null;
    // When we can compare several songs directly, don't keep favoring the first
    // provider result. Scale the whole pool together, including unmeasured discoveries.
    boolean adaptiveVariety = configBoolean(cfg, "recommendations.adaptive-variety", true);
    // Widen the shortlist when the extra audio evidence can otherwise concentrate picks.
    // A configured numerical limit always wins.
    boolean widen = adaptiveVariety && measuredPool && effectiveMode != RecommendationMode.FAMILIAR;
    int topK = Math.clamp(configInt(cfg, "recommendations.softmax-top-k", widen ? 15 : 12), 1, 15);
    // A small, fully measured first draw already has a direct level comparison.
    // Avoid counting the same gap twice when there are no other options to shortlist.
    boolean protectJump = !measuredPool || !history.prior().isEmpty() || activePool.size() > topK;
    if (adaptiveVariety && activePool.size() >= 4) {
      if (effectiveMode == RecommendationMode.EXPLORE) cacheBonusValue = 0;
      if (effectiveMode == RecommendationMode.SIMILAR) cacheBonusValue *= 0.5;
      if (coldStart && !window.isEmpty()) {
        var current = batchFeatures.get(window.getFirst());
        int comparable = 0;
        for (var ev : activePool) {
          var candidate = batchFeatures.get(ev.candidate.track().id());
          if (AudioTransition.comparable(current, candidate, transitionWeight, tempoWeight, moodWeight)) {
            comparable++;
          }
        }
        coldRadioWeight *= 1 - 0.55 * comparable / activePool.size();
      }
    }
    int currentYear = Year.now().getValue();
    List<RecommendationCandidate> scored = new ArrayList<>();
    Map<String, Double> stationAdjustments = new HashMap<>();
    Map<String, Map<String, Object>> candidateFeaturesMap = new HashMap<>();
    Map<String, Double> candidateLearnedScoresMap = new HashMap<>();
    Map<String, Double> candidateHeuristicScoresMap = new HashMap<>();

    for (CandidateEvaluation ev : activePool) {
      double effectiveNovelty = ev.novelty;
      int candYear = extractReleaseYear(ev.candidate.track().title());
      boolean hasRecent = candYear >= 1950;
      double recentScore = hasRecent ? calculateRecentReleaseScore(candYear, currentYear) : 0.0;
      if (hasRecent && effectiveMode == RecommendationMode.EXPLORE) {
        // Boost novelty in EXPLORE mode with recent release feature (Task 4.3)
        effectiveNovelty = (ev.novelty * 0.80) + (recentScore * 0.20);
      }
      double heuristicScore =
          calculateCandidateScore(
              ev.genreCosine,
              ev.hasGenre,
              ev.artistAffinity,
              ev.continuity,
              ev.familiarity,
              ev.quality,
              effectiveNovelty,
              0.0,
              false,
              weights,
              minFeatureCoverage,
              ev.monopolyMultiplier,
              ev.candidate.cachedLocally(),
              cacheBonusValue,
              minFeatures,
              confidenceFloor);
      if (heuristicScore >= 0.0) {
        Map<String, Object> feat = new LinkedHashMap<>();
        feat.put("genreCosine", ev.hasGenre ? ev.genreCosine : null);
        feat.put("artistAffinity", ev.artistAffinity);
        feat.put("continuity", ev.continuity);
        feat.put("familiarity", ev.familiarity);
        feat.put("quality", ev.quality);
        feat.put("novelty", effectiveNovelty);
        feat.put("monopolyMultiplier", ev.monopolyMultiplier);
        feat.put("recentRelease", hasRecent ? recentScore : null);
        candidateFeaturesMap.put(ev.candidate.track().id(), feat);

        Map<String, Double> normFeats = new HashMap<>();
        normFeats.put("genre_match", ev.hasGenre ? ev.genreCosine : 0.5);
        normFeats.put("artist_affinity", ev.artistAffinity);
        normFeats.put("continuity", ev.continuity);
        normFeats.put("familiarity", ev.familiarity);
        normFeats.put("quality", ev.quality);
        normFeats.put("novelty", effectiveNovelty);

        Double learnedScore = null;
        double finalScore = heuristicScore;
        if (learnedRanker != null && learnedRanker.isLoaded()) {
          learnedScore = learnedRanker.computeLearnedScore(normFeats);
          if (allowLearnedBlend) {
            finalScore = learnedRanker.blend(heuristicScore, learnedScore);
          }
        }

        if (coldStart && ev.candidate.fromSeed(seed) && ev.candidate.radioPosition() >= 0) {
          int rank = ev.candidate.radioPosition() + 1;
          // With actual genre evidence the provider order is only a tie breaker.
          double confidence = ev.hasGenre && !seedGenres.isEmpty() ? 0.25 : 1.0;
          finalScore += coldRadioWeight * confidence / rank;
          feat.put("seedRadioPosition", rank);
        }

        if (recentRadioIds.contains(ev.candidate.track().id())) {
          // Favor agreement between consecutive stations. A prior-only result is a
          // softer bridge when the current list is dominated by one artist.
          boolean overlap = ev.candidate.fromSeed(seed);
          double agreement = overlap ? 0.12 : 0.055;
          finalScore += evidence == null ? agreement : agreement * 0.5;
          feat.put("recentRadio", overlap ? "both" : "previous");
        }

        if (ev.stationMatch >= 0.0) {
          // Keep a soft preference for the original style. Recent artist penalties still apply.
          finalScore += 0.12 * ev.stationMatch * ev.monopolyMultiplier;
          feat.put("stationMatch", ev.stationMatch);
        } else if (ev.artistBridge) {
          finalScore += 0.04 * ev.quality;
        }
        if (ev.artistBridge) {
          feat.put("relatedRadioArtist", true);
          feat.put("artistBridgeConfirmed", ev.stationMatch >= 0);
        }

        var tf = batchFeatures.get(ev.candidate.track().id());
        var transition = AudioTransition.compare(window, batchFeatures, tf);
        Double moodMatch = null;
        if (seedMood != null) {
          Track track = ev.candidate.track();
          Mood mood = Mood.from(track.title(), getCachedGenresForArtist(track.artist(), candidateGenreCache));
          moodMatch = seedMood.match(mood, transition.activityMatch());
        }
        double adjustment = transition.adjustment(transitionWeight, tempoWeight, moodWeight, moodMatch);
        if (energyEvidence != null && !AudioTransition.hasEnergy(tf)) {
          Track t = ev.candidate.track();
          var estimate = energyEvidence.estimate(t,
              getCachedGenresForArtist(t.artist(), candidateGenreCache), ev.candidate.fromSeed(seed), profile);
          if (estimate != null) {
            adjustment += estimate.adjustment(transitionWeight);
            feat.put("energyEstimateSource", estimate.source());
            feat.put("estimatedEnergyMatch", estimate.match());
            feat.put("energyEstimateConfidence", estimate.confidence());
            feat.put("estimatedJumpRisk", estimate.jumpRisk());
          }
        }
        double penalty = protectJump
            ? AudioTransition.jumpPenalty(currentFeatures, tf, transitionWeight) : 0;
        if (AudioTransition.hasEnergy(originFeatures) && measuredSeed && AudioTransition.hasEnergy(tf)) {
          double delta = AudioTransition.stationAdjustment(originFeatures, currentFeatures, tf, stationWeight);
          if (effectiveMode == RecommendationMode.EXPLORE) delta *= 0.65;
          stationAdjustments.put(ev.candidate.track().id(), delta);
          feat.put("stationEnergyAdjustment", delta);
        }
        adjustment = Math.clamp(adjustment - penalty, -0.15, 0.09);
        feat.put("energyJumpPenalty", penalty);
        // Let exploration take a slightly wider step without making tempo a hard filter.
        if (effectiveMode == RecommendationMode.EXPLORE) adjustment *= 0.65;
        finalScore = Math.max(0.0, finalScore + adjustment);

        Double candidateEnergy = tf == null ? null : tf.energy();
        if (candidateEnergy != null && (!Double.isFinite(candidateEnergy)
            || candidateEnergy < 0 || candidateEnergy > 1)) candidateEnergy = null;
        if (contextEnabled && candidateEnergy == null) {
          candidateEnergy = estimateEnergyFromGenre(
              getCachedGenresForArtist(ev.candidate.track().artist(), candidateGenreCache));
        }

        Double contextMatch = null;
        if (contextEnabled && contextSnapshot != null && candidateEnergy != null) {
          contextMatch =
              Math.max(0.0, 1.0 - Math.abs(candidateEnergy - contextSnapshot.targetEnergy()));
          finalScore = (finalScore * (1.0 - contextWeight)) + (contextMatch * contextWeight);
        }

        feat.put("contextMatch", contextMatch);
        feat.put("candidateEnergy", candidateEnergy);
        feat.put("energyTransitionMatch", transition.energyMatch());
        feat.put("tempoTransitionMatch", transition.tempoMatch());
        feat.put("activityMatch", transition.activityMatch());
        feat.put("moodMatch", moodMatch);
        feat.put("audioTransitionAdjustment", adjustment);
        feat.put("targetEnergy", contextSnapshot != null ? contextSnapshot.targetEnergy() : null);

        candidateLearnedScoresMap.put(ev.candidate.track().id(), learnedScore);
        candidateHeuristicScoresMap.put(ev.candidate.track().id(), heuristicScore);

        String reason =
            buildExplainabilityReason(
                effectiveMode,
                ev.candidate.source(),
                ev.genreCosine,
                ev.hasGenre,
                ev.artistAffinity,
                ev.continuity,
                ev.familiarity,
                ev.quality,
                effectiveNovelty,
                weights);
        scored.add(
            new RecommendationCandidate(
                ev.candidate.track(),
                finalScore,
                ev.candidate.source(),
                reason,
                ev.candidate.cachedLocally()));
      } else {
        rejectionCounts.merge("insufficient_features", 1, Integer::sum);
      }
    }

    if (scored.isEmpty()) {
      return Collections.emptyList();
    }

    // MMR Diversity and Softmax Selection (Task 2.8)
    Collections.sort(scored);
    List<RecommendationCandidate> shortlist = evidence == null ? scored
        : reserveDiscoverySlots(scored, evidence.tracks(), topK);
    MmrSelection mmrSel =
        selectViaMmrAndSoftmax(shortlist, profile, candidateGenreCache, cfg, topK,
            adaptiveVariety && effectiveMode != RecommendationMode.FAMILIAR, stationAdjustments, rng);
    List<CandidateSelector.MmrCandidate> mmrList = mmrSel.mmrList();
    RecommendationCandidate chosen = mmrSel.chosen();
    if (chosen == null) {
      chosen = scored.get(0);
    }

    // Calculate actual marginal selection propensities P(c selected)
    double[] softmaxProbs =
        CandidateSelector.computeSoftmaxProbabilities(mmrList, mmrSel.softmaxTemp());
    Map<String, Double> mmrSoftmaxProbMap = new HashMap<>();
    for (int i = 0; i < mmrList.size(); i++) {
      RecommendationCandidate cand = mmrList.get(i).candidate();
      if (cand != null && cand.track() != null) {
        mmrSoftmaxProbMap.put(cand.track().id(), softmaxProbs[i]);
      }
    }

    String impressionId = UUID.randomUUID().toString();

    List<RankedPick> picks = new ArrayList<>();
    picks.add(
        new RankedPick(
            chosen.track(),
            effectiveMode,
            chosen.source(),
            chosen.reason(),
            chosen.score(),
            impressionId));

    for (CandidateSelector.MmrCandidate mmr : mmrList) {
      if (picks.size() >= 3) break;
      RecommendationCandidate cand = mmr.candidate();
      if (cand == null || cand.track() == null) continue;
      boolean already = false;
      for (RankedPick p : picks) {
        if (p.track() != null
            && p.track().id() != null
            && p.track().id().equals(cand.track().id())) {
          already = true;
          break;
        }
      }
      if (!already) {
        picks.add(
            new RankedPick(
                cand.track(),
                effectiveMode,
                cand.source(),
                cand.reason(),
                cand.score(),
                impressionId));
      }
    }

    long elapsed = System.currentTimeMillis() - startTime;
    boolean telemetryEnabled = configBoolean(cfg, "recommendations.telemetry.enabled", true);
    int topNLogged = Math.max(0, configInt(cfg, "recommendations.telemetry.top-n-logged", 20));
    if (telemetryEnabled && plugin != null && plugin.cache() != null) {
      List<TrackCache.CandidateTelemetry> telemList = new ArrayList<>();
      Set<String> loggedIds = new HashSet<>();
      int topLimit = Math.min(topNLogged, scored.size());
      for (int i = 0; i < topLimit; i++) {
        RecommendationCandidate sc = scored.get(i);
        String tid = sc.track().id();
        loggedIds.add(tid);
        telemList.add(
            buildCandidateTelemetry(
                sc,
                i + 1,
                chosen.track().id().equals(tid),
                effectiveModeProbability,
                mmrSoftmaxProbMap,
                candidateFeaturesMap,
                candidateHeuristicScoresMap,
                candidateLearnedScoresMap));
      }
      if (!loggedIds.contains(chosen.track().id())) {
        telemList.add(
            buildCandidateTelemetry(
                chosen,
                topLimit + 1,
                true,
                effectiveModeProbability,
                mmrSoftmaxProbMap,
                candidateFeaturesMap,
                candidateHeuristicScoresMap,
                candidateLearnedScoresMap));
      }

      String modelVersion = "heuristic";
      if (learnedRanker != null && learnedRanker.isLoaded()) {
        modelVersion = (allowLearnedBlend ? "learned:" : "shadow:") + learnedRanker.getVersion();
      }

      String modeFallbacksJson = GSON.toJson(fallbacks);
      plugin
          .cache()
          .logRecImpression(
              impressionId,
              System.currentTimeMillis(),
              profile != null ? profile.getPlayerUuid() : null,
              profile != null && !profile.getSourceProfiles().isEmpty() ? profile.getPlayerUuid() : null,
              seed != null ? seed.id() : null,
              "v2",
              modelVersion,
              requestedMode.name(),
              effectiveMode.name(),
              effectiveModeProbability,
              modeFallbacksJson,
              chosenLevel,
              candidates.size(),
              chosenEligible.size(),
              GSON.toJson(rejectionCounts),
              "{}",
              elapsed,
              chosen.track().id(),
              telemList);
    }

    return picks;
  }

  private static void addTrackKeys(List<Track> tracks, Set<String> keys) {
    if (tracks == null) return;
    for (Track t : tracks) {
      if (t != null) {
        if (t.id() != null) keys.add(t.id());
        String k = RecordingIdentity.compositionKey(t.title(), t.artist());
        if (!k.isEmpty()) keys.add(k);
      }
    }
  }

  private static boolean matchesKeySet(String id, String compKey, Set<String> keys) {
    return (id != null && keys.contains(id)) || (!compKey.isEmpty() && keys.contains(compKey));
  }

  private static TrackCache.CandidateTelemetry buildCandidateTelemetry(
      RecommendationCandidate sc,
      int rank,
      boolean isSelected,
      double effectiveModeProbability,
      Map<String, Double> mmrSoftmaxProbMap,
      Map<String, Map<String, Object>> candidateFeaturesMap,
      Map<String, Double> candidateHeuristicScoresMap,
      Map<String, Double> candidateLearnedScoresMap) {
    String tid = sc.track().id();
    double selectionProbability = effectiveModeProbability * mmrSoftmaxProbMap.getOrDefault(tid, 0.0);
    String featsJson = GSON.toJson(candidateFeaturesMap.getOrDefault(tid, Collections.emptyMap()));
    double hScore = candidateHeuristicScoresMap.getOrDefault(tid, sc.score());
    Double lScore = candidateLearnedScoresMap.get(tid);
    return new TrackCache.CandidateTelemetry(
        tid,
        rank,
        sc.source().name(),
        sc.score(),
        hScore,
        lScore,
        selectionProbability,
        isSelected,
        featsJson);
  }

  /** Keep the original list from filling every sampling slot when fresh results are competitive.
   * No forced selections, and no lost slots on a sparse station. Input is sorted by score. */
  static List<RecommendationCandidate> reserveDiscoverySlots(
      List<RecommendationCandidate> scored, Set<String> stationIds, int topK) {
    if (topK < 3 || scored.size() <= topK || stationIds.isEmpty()) return scored;
    int reserved = topK / 3;
    double floor = scored.get(topK - reserved - 1).score() - 0.18;
    int alternatives = 0;
    for (var c : scored) {
      if (c.score() < floor || alternatives == reserved) break;
      if (!stationIds.contains(c.track().id())) alternatives++;
    }
    if (alternatives == 0) return scored;
    List<RecommendationCandidate> result = new ArrayList<>();
    int remaining = topK - alternatives;
    for (var c : scored) {
      if (stationIds.contains(c.track().id())) {
        if (remaining == 0) continue;
        remaining--;
      }
      result.add(c);
    }
    return result;
  }

  private MmrSelection selectViaMmrAndSoftmax(
      List<RecommendationCandidate> mmrPool,
      PlayerTasteProfile profile,
      Map<String, List<String>> candidateGenreCache,
      FileConfiguration cfg,
      int softmaxTopK,
      boolean adaptiveVariety,
      Map<String, Double> stationAdjustments,
      Random rng) {
    List<Track> recentTracks = recentArtistWindow(profile, mmrPool, adaptiveVariety);
    Map<String, List<String>> artistGenreMap =
        buildArtistGenreMap(mmrPool, recentTracks, candidateGenreCache);
    double lambda = Math.clamp(configDouble(cfg, "recommendations.mmr-lambda", 0.70), 0.0, 1.0);
    double softmaxTemp =
        (cfg != null) ? configDouble(cfg, "recommendations.softmax-temperature", 0.08) : 0.0;
    List<CandidateSelector.MmrCandidate> mmrList =
        CandidateSelector.greedyMmr(mmrPool, recentTracks, artistGenreMap, lambda, softmaxTopK,
            adaptiveVariety && softmaxTemp > 0);
    if (adaptiveVariety) mmrList = CandidateSelector.spreadCloseScores(mmrList, softmaxTemp);
    mmrList = CandidateSelector.balanceStationEnergy(mmrList, stationAdjustments, softmaxTemp);
    RecommendationCandidate chosen = CandidateSelector.softmaxSample(mmrList, softmaxTemp, rng);
    if (chosen == null && !mmrList.isEmpty()) {
      chosen = mmrList.get(0).candidate();
    }
    return new MmrSelection(mmrList, chosen, softmaxTemp);
  }

  private static String extractYouTubeId(Track track) {
    if (track == null) return null;
    String id = track.id();
    if (id != null && YOUTUBE_ID_PATTERN.matcher(id).matches()) {
      return id;
    }
    String url = track.sourceUrl();
    if (url == null) return null;
    java.util.regex.Matcher m = YOUTUBE_URL_ID_PATTERN.matcher(url);
    return m.find() ? m.group(1) : null;
  }

  public double getMonopolyMultiplier(int occurrences) {
    if (occurrences <= 0) return 1.00;
    java.util.List<Double> configured =
        (plugin != null && plugin.getConfig() != null)
            ? plugin.getConfig().getDoubleList("recommendations.monopoly.multipliers")
            : null;
    if (configured != null && !configured.isEmpty()) {
      if (occurrences >= configured.size()) {
        return configured.get(configured.size() - 1);
      }
      return configured.get(occurrences);
    }
    // Defaults: 0 -> 1.00, 1 -> 0.80, 2 -> 0.40, >= 3 -> 0.15
    if (occurrences == 1) return 0.80;
    if (occurrences == 2) return 0.40;
    return 0.15;
  }
}
