package dev.redbeastsam.vibesindev.recommendation;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

/** Central coordinator for the autoplay recommendation system and taste profile management. */
public final class RecommendationManager implements org.bukkit.event.Listener {
  private final VibesInDevPlugin plugin;
  private final GenreResolver genreResolver;
  private final ArtistLineageEnricher enricher;
  private RecommendationEngine engine;

  /** Per-player taste profile models. */
  private final Map<UUID, PlayerTasteProfile> tasteProfiles = new ConcurrentHashMap<>();

  // One readiness future per login. Saves depend on this exact load, even after a fast reconnect.
  private final Map<UUID, CompletableFuture<Void>> profileLoads = new ConcurrentHashMap<>();

  /** Serializes per-player SQLite profile saves in strict FIFO order. */
  private final ConcurrentHashMap<UUID, CompletableFuture<Void>> saveChains =
      new ConcurrentHashMap<>();

  /** Per-player autoplay toggle. Absent = use config/network default. */
  private final ConcurrentHashMap<UUID, Boolean> autoplayStates = new ConcurrentHashMap<>();

  /** Per-party autoplay toggle (keyed by party UUID). */
  private final ConcurrentHashMap<UUID, Boolean> partyAutoplayStates = new ConcurrentHashMap<>();

  private final MinecraftContextSampler contextSampler;
  private java.time.Clock clock;
  private final Map<UUID, Long> lastFamiliarSyncAt = new ConcurrentHashMap<>();
  private static final int MAX_ENRICHED_ARTISTS = 5000;
  private final Set<String> enrichedArtists = ConcurrentHashMap.newKeySet();
  private final java.util.concurrent.atomic.AtomicBoolean rankerTrainingInFlight =
      new java.util.concurrent.atomic.AtomicBoolean(false);
  private final java.util.concurrent.atomic.AtomicLong lastRankerTrainAttemptAt =
      new java.util.concurrent.atomic.AtomicLong(0L);
  private static final long AUTO_TRAIN_COOLDOWN_MS = 6L * 3600_000L;

  public RecommendationManager(VibesInDevPlugin plugin) {
    this(plugin, null, java.time.Clock.systemUTC());
  }

  public RecommendationManager(VibesInDevPlugin plugin, RecommendationEngine engine) {
    this(plugin, engine, java.time.Clock.systemUTC());
  }

  public RecommendationManager(
      VibesInDevPlugin plugin, RecommendationEngine engine, java.time.Clock clock) {
    this.plugin = plugin;
    this.clock = (clock != null) ? clock : java.time.Clock.systemUTC();
    this.genreResolver = new GenreResolver(plugin);
    this.enricher = new ArtistLineageEnricher(plugin);
    this.contextSampler = new MinecraftContextSampler(plugin);
    this.engine = (engine != null) ? engine : new RecommendationEngine(plugin, this.genreResolver);
    loadProtectedArtistNames();
    loadConfiguredLineages();
    initTelemetryPruning();
    if (plugin != null && org.bukkit.Bukkit.getServer() != null) {
      try {
        org.bukkit.Bukkit.getPluginManager().registerEvents(this.contextSampler, plugin);
      } catch (Throwable ignored) {
      }
    }
  }

  public void setClock(java.time.Clock clock) {
    this.clock = (clock != null) ? clock : java.time.Clock.systemUTC();
  }

  public java.time.Clock getClock() {
    return this.clock;
  }

  /** Reloads recommendation configuration and applies it to all cached player taste profiles. */
  public void reloadConfig() {
    loadProtectedArtistNames();
    loadConfiguredLineages();
    org.bukkit.configuration.file.FileConfiguration config =
        (plugin != null) ? plugin.getConfig() : null;
    if (config != null) {
      for (PlayerTasteProfile profile : tasteProfiles.values()) {
        if (profile != null) {
          profile.configureFromConfig(config);
        }
      }
    }
  }

  private void applyConfig(PlayerTasteProfile profile) {
    if (profile == null || plugin == null) return;
    org.bukkit.configuration.file.FileConfiguration config = plugin.getConfig();
    if (config != null) {
      profile.configureFromConfig(config);
    }
  }

  private void loadProtectedArtistNames() {
    if (plugin != null && plugin.getConfig() != null) {
      List<String> protectedNames =
          plugin.getConfig().getStringList("recommendations.artist-name-protect");
      if (protectedNames != null && !protectedNames.isEmpty()) {
        ArtistNames.addProtectedNames(protectedNames);
      }
    }
  }

  public MinecraftContextSampler contextSampler() {
    return contextSampler;
  }

  private void initTelemetryPruning() {
    if (plugin != null && plugin.cache() != null) {
      int retentionDays =
          (plugin.getConfig() != null)
              ? plugin.getConfig().getInt("recommendations.telemetry.retention-days", 30)
              : 30;
      CompletableFuture.runAsync(() -> plugin.cache().pruneRecTelemetry(retentionDays));
      if (org.bukkit.Bukkit.getServer() != null) {
        try {
          org.bukkit.Bukkit.getScheduler()
              .runTaskTimerAsynchronously(
                  plugin,
                  () -> plugin.cache().pruneRecTelemetry(retentionDays),
                  20L * 3600 * 24,
                  20L * 3600 * 24);
        } catch (Exception ignored) {
          // Ignored in unit test environments without bukkit scheduler
        }
      }
    }
  }

  public void setEngine(RecommendationEngine engine) {
    this.engine = engine;
  }

  public GenreResolver genreResolver() {
    return genreResolver;
  }

  public ArtistLineageEnricher enricher() {
    return enricher;
  }

  public RecommendationEngine engine() {
    return engine;
  }

  // =========================================================
  // TASTE PROFILE MANAGEMENT
  // =========================================================

  private PlayerTasteProfile getOrCreateCanonicalProfile(UUID playerUuid) {
    return tasteProfiles.computeIfAbsent(
        playerUuid,
        id -> {
          PlayerTasteProfile fresh = new PlayerTasteProfile(id, clock);
          applyConfig(fresh);
          return fresh;
        });
  }

  private synchronized CompletableFuture<Void> ensureHydratedAsync(UUID uuid, PlayerTasteProfile profile) {
    if (plugin == null || plugin.cache() == null) return CompletableFuture.completedFuture(null);
    return profileLoads.computeIfAbsent(uuid, id -> {
      profile.beginLoad();
      // Capture only writes from a previous login. Awaiting future writes would deadlock.
      CompletableFuture<Void> prior = saveChains.getOrDefault(id, CompletableFuture.completedFuture(null));
      return prior.handle((ignored, error) -> null)
          .thenRunAsync(() -> hydrateProfileFromDiskSync(id, profile))
          .whenComplete((ignored, failure) -> {
            profile.finishLoad();
            if (failure != null && plugin.getLogger() != null) {
              plugin.getLogger().warning("Taste profile load failed. Skipping saves for this login: " + failure);
            }
          });
    });
  }

  public synchronized PlayerTasteProfile getOrCreateProfile(UUID uuid) {
    if (uuid == null) return null;
    PlayerTasteProfile profile = getOrCreateCanonicalProfile(uuid);
    ensureHydratedAsync(uuid, profile);
    return profile;
  }

  public synchronized CompletableFuture<PlayerTasteProfile> loadProfileAsync(UUID uuid) {
    if (uuid == null) return CompletableFuture.completedFuture(null);
    PlayerTasteProfile profile = getOrCreateCanonicalProfile(uuid);
    return ensureHydratedAsync(uuid, profile).thenApply(ignored -> profile);
  }

  public PlayerTasteProfile loadProfileFromDiskSync(UUID uuid) {
    return loadProfileAsync(uuid).join();
  }

  private void hydrateProfileFromDiskSync(UUID playerUuid, PlayerTasteProfile profile) {
    if (plugin == null || plugin.cache() == null || profile == null) return;
    applyConfig(profile);

    // 1. Restore persistent profile snapshot from SQLite
    dev.redbeastsam.vibesindev.cache.TrackCache.TasteProfileSnapshot snapshot =
        plugin.cache().loadTasteProfile(playerUuid);
    if (snapshot != null) {
      profile.restoreFromSnapshot(snapshot);
    }

    // 2. Restore the last 50 plays. The profile applies both time and count limits at scoring.
    // A reconnect must not reset the count-based cooldown when the time window has elapsed.
    List<PlayerTasteProfile.FatigueEntry> recentFatigue =
        plugin.cache().getRecentFatigueHistory(playerUuid, 50, Long.MAX_VALUE);
    if (recentFatigue != null && !recentFatigue.isEmpty()) {
      profile.restoreFatigue(recentFatigue);
    }

    // 3. Fallback: if artist affinities are still empty, bootstrap from SQLite play history
    if (profile.getArtistAffinities().isEmpty()) {
      Map<String, Integer> top = plugin.cache().getTopArtistsForPlayer(playerUuid, 50);
      if (!top.isEmpty()) {
        List<String> artists = new ArrayList<>(top.keySet());
        long previousLastSync = profile.getLastSyncTimestamp();
        profile.ingestSpotifyArtists(artists, null);
        profile.setLastSyncTimestamp(previousLastSync);
      }
    }

    // 4. Refresh cached Spotify familiar tracks if enabled and past refresh-hours
    if (tasteProfiles.get(playerUuid) == profile) refreshSpotifyFamiliarIfNeeded(playerUuid, profile);
  }

  @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.MONITOR)
  public void onPlayerPreLogin(org.bukkit.event.player.AsyncPlayerPreLoginEvent event) {
    if (event.getLoginResult() == org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.ALLOWED) {
      loadProfileAsync(event.getUniqueId());
    }
  }

  /** Records a track played by a player to update their taste profile and fatigue history. */
  public enum Outcome {
    COMPLETED,
    SKIPPED_EARLY,
    SKIPPED_LATE,
    REPEATED,
    REQUEUED,
    AFK_OR_UNKNOWN,
    DISCONNECTED,
    MANUAL_STOP
  }

  // /music why keeps the last pick. Training only consumes a matching active playback once.
  private final Map<UUID, RankedPick> activePicks = new ConcurrentHashMap<>();

  public void startStation(UUID target, Track track) {
    if (target != null && track != null) getOrCreateSessionContext(target).startStation(track);
  }

  public void activatePick(UUID target, RankedPick pick) {
    if (target == null) return;
    activePicks.remove(target);
    if (pick == null) return;
    setLastAutoplayPick(target, pick);
    activePicks.put(target, pick);
  }

  public void recordPartyStart(UUID partyId, Set<UUID> listeners, RankedPick pick) {
    activatePick(partyId, pick);
    if (pick != null) {
      partyPickCounters.computeIfAbsent(partyId, k -> new java.util.concurrent.atomic.AtomicInteger())
          .incrementAndGet();
      for (UUID listener : listeners) setLastAutoplayPick(listener, pick);
    }
  }

  public void recordStart(UUID playerUuid, Track track) {
    if (playerUuid == null || track == null) return;
    activePicks.remove(playerUuid);
    getOrCreateProfile(playerUuid).recordStart(track);
    if (track.artist() != null) {
      CompletableFuture.runAsync(() -> genreResolver.warmCandidateGenres(List.of(track.artist())));
    }
  }

  public void recordOutcome(
      UUID playerUuid, Track track, long playedMs, long durationMs, Outcome outcome) {
    if (playerUuid == null || track == null) return;
    RankedPick pick = consumePick(playerUuid, track);
    recordListenerOutcome(playerUuid, track, playedMs, durationMs, outcome, pick);
    logOutcome(pick, playedMs, durationMs, outcome);
  }

  public void recordPartyOutcome(UUID partyId, Set<UUID> listeners, Track track,
      long playedMs, long durationMs, Outcome outcome) {
    RankedPick pick = consumePick(partyId, track);
    if (listeners.isEmpty()) return;
    for (UUID listener : listeners) {
      recordListenerOutcome(listener, track, playedMs, durationMs, outcome, pick);
    }
    List<String> genres = genreResolver.getMemoryCachedGenres(track.artist());
    SessionContext session = getOrCreateSessionContext(partyId);
    if (outcome == Outcome.COMPLETED) {
      session.recordCompletedTrack(track, genres, RecommendationEngine.extractReleaseYear(track.title()), null);
    } else if (outcome == Outcome.SKIPPED_EARLY) {
      session.recordEarlySkip(track, genres);
    }
    logOutcome(pick, playedMs, durationMs, outcome);
  }

  /** Only the recommendation currently playing, never a prediction or an earlier play. */
  public RankedPick activePick(UUID id, Track track) {
    if (id == null || track == null || track.id() == null) return null;
    RankedPick pick = activePicks.get(id);
    return pick != null && track.id().equals(pick.track().id()) ? pick : null;
  }

  private RankedPick consumePick(UUID id, Track track) {
    RankedPick pick = activePick(id, track);
    return pick != null && activePicks.remove(id, pick) ? pick : null;
  }

  private void recordListenerOutcome(UUID playerUuid, Track track, long playedMs,
      long durationMs, Outcome outcome, RankedPick lastPick) {
    if (outcome == null || outcome == Outcome.DISCONNECTED || outcome == Outcome.MANUAL_STOP
        || outcome == Outcome.AFK_OR_UNKNOWN) return;
    PlayerTasteProfile profile = getOrCreateProfile(playerUuid);
    profile.recordOutcome(
        track, playedMs, durationMs, outcome, plugin != null ? plugin.getConfig() : null);

    // Task 2.1: Ingest track genres on completion or steer session on early skip
    List<String> cachedGenres =
        (genreResolver != null && track.artist() != null)
            ? genreResolver.getMemoryCachedGenres(track.artist())
            : Collections.emptyList();
    if (cachedGenres == null) {
      cachedGenres = Collections.emptyList();
    }

    if (outcome == Outcome.COMPLETED) {
      double gain =
          (plugin != null
                  && plugin.getConfig() != null
                  && plugin.getConfig().contains("recommendations.signals.completion-gain"))
              ? plugin
                  .getConfig()
                  .getDouble("recommendations.signals.completion-gain", profile.getCompletionGain())
              : profile.getCompletionGain();
      if (genreResolver != null && track.artist() != null) {
        if (!cachedGenres.isEmpty()) {
          profile.ingestArtistGenres(cachedGenres, gain);
        } else if (plugin != null && plugin.cache() != null) {
          final String artist = track.artist();
          CompletableFuture.runAsync(
              () -> {
                List<String> dbGenres = genreResolver.getCachedGenres(artist);
                if (dbGenres != null
                    && !dbGenres.isEmpty()
                    && tasteProfiles.get(playerUuid) == profile) {
                  profile.ingestArtistGenres(dbGenres, gain);
                  saveProfile(playerUuid);
                }
              });
        }
      }

      // Task 3.2: Ingest into session context
      SessionContext sc = getOrCreateSessionContext(playerUuid);
      sc.recordCompletedTrack(track, cachedGenres, RecommendationEngine.extractReleaseYear(track.title()), null);
      triggerArtistEnrichmentAsync(track.artist());
    } else if (outcome == Outcome.SKIPPED_EARLY) {
      getOrCreateSessionContext(playerUuid).recordEarlySkip(track, cachedGenres);
    }

    if (lastPick != null && track.id() != null && track.id().equals(lastPick.track().id())) {
      boolean adaptive =
          (plugin != null && plugin.getConfig() != null)
              && plugin.getConfig().getBoolean("recommendations.exploration.adaptive", false);
      if (adaptive && lastPick.mode() == RecommendationMode.EXPLORE) {
        profile.recordExploreOutcome(outcome, plugin != null ? plugin.getConfig() : null);
      }
    }

    saveProfile(playerUuid);
  }

  private void logOutcome(RankedPick pick, long playedMs, long durationMs, Outcome outcome) {
    if (pick == null || outcome == null) return;
    String imprId = pick.impressionId();
    if (imprId != null && plugin != null && plugin.cache() != null) {
      double outcomeRatio =
          (durationMs > 0)
              ? Math.min(1.0, (double) playedMs / durationMs)
              : (outcome == Outcome.COMPLETED ? 1.0 : 0.0);
      plugin
          .cache()
          .updateRecImpressionOutcome(
              imprId, outcomeRatio, outcome != null ? outcome.name() : "UNKNOWN");
      if (outcome == Outcome.COMPLETED || outcome == Outcome.SKIPPED_EARLY
          || (outcome == Outcome.SKIPPED_LATE && outcomeRatio < 0.5)) {
        maybeAutoTrainRankerAsync();
      }
    }
  }

  @Deprecated
  public void recordPlay(UUID playerUuid, Track track) {
    recordStart(playerUuid, track);
  }

  public void recordPlaylistAdd(UUID playerUuid, Track track) {
    if (playerUuid == null || track == null) return;
    recordPlaylistAdds(playerUuid, List.of(track));
  }

  public void recordPlaylistAdds(UUID playerUuid, List<Track> tracks) {
    if (playerUuid == null || tracks.isEmpty()) return;
    PlayerTasteProfile profile = getOrCreateProfile(playerUuid);
    tracks.forEach(profile::recordPlaylistAdd);
    saveProfile(playerUuid);
  }

  public void recordLike(UUID playerUuid, Track track) {
    if (playerUuid == null || track == null) return;
    getOrCreateProfile(playerUuid).recordLike(track);
    triggerArtistEnrichmentAsync(track.artist());
    saveProfile(playerUuid);
  }

  private void triggerArtistEnrichmentAsync(String artist) {
    if (enricher == null || artist == null || artist.isBlank()) {
      return;
    }
    String norm = ArtistNames.normalize(artist);
    if (norm.isEmpty()) {
      return;
    }
    if (enrichedArtists.size() >= MAX_ENRICHED_ARTISTS) {
      enrichedArtists.clear();
    }
    if (!enrichedArtists.add(norm)) {
      return;
    }
    CompletableFuture.runAsync(() -> enricher.enrichArtist(artist));
  }

  public void recordDislike(UUID playerUuid, Track track) {
    if (playerUuid == null || track == null) return;
    getOrCreateProfile(playerUuid).recordDislike(track);
    List<String> genres =
        (genreResolver != null && track.artist() != null)
            ? genreResolver.getMemoryCachedGenres(track.artist())
            : Collections.emptyList();
    getOrCreateSessionContext(playerUuid).recordEarlySkip(track, genres);
    saveProfile(playerUuid);
  }

  private void maybeAutoTrainRankerAsync() {
    if (plugin == null || plugin.cache() == null || engine == null || engine.learnedRanker() == null) {
      return;
    }
    var cfg = plugin.getConfig();
    if (cfg == null || !cfg.getBoolean("recommendations.ranker.auto-train", true)) {
      return;
    }
    long now = clock.millis();
    long last = lastRankerTrainAttemptAt.get();
    if (last > 0L && (now - last) < AUTO_TRAIN_COOLDOWN_MS) {
      return;
    }
    if (!lastRankerTrainAttemptAt.compareAndSet(last, now)) {
      return;
    }
    trainRankerAsync(false);
  }

  /** Trains and hot-reloads the in-plugin LearnedRanker from persisted recommendation telemetry. */
  public CompletableFuture<LearnedRanker.TrainingResult> trainRankerAsync(boolean forceMinimumOverride) {
    if (plugin == null || plugin.cache() == null || engine == null || engine.learnedRanker() == null) {
      return CompletableFuture.completedFuture(
          new LearnedRanker.TrainingResult(false, 0, 0.0, "Recommendation ranker is unavailable."));
    }
    if (!rankerTrainingInFlight.compareAndSet(false, true)) {
      return CompletableFuture.completedFuture(
          new LearnedRanker.TrainingResult(false, 0, 0.0, "Ranker training is already running."));
    }
    var cfg = plugin.getConfig();
    int retentionDays =
        (cfg != null) ? Math.max(1, cfg.getInt("recommendations.telemetry.retention-days", 30)) : 30;
    int minRequired =
        forceMinimumOverride
            ? 10
            : Math.max(
                10,
                (cfg != null) ? cfg.getInt("recommendations.ranker.min-labeled-outcomes", 500) : 500);
    String weightsPath =
        (cfg != null) ? cfg.getString("recommendations.ranker.weights-file", "ranker_weights.json") : "ranker_weights.json";
    if (weightsPath == null || weightsPath.isBlank()) {
      weightsPath = "ranker_weights.json";
    }
    java.io.File targetFile = new java.io.File(weightsPath);
    if (!targetFile.isAbsolute() && plugin.getDataFolder() != null) {
      targetFile = new java.io.File(plugin.getDataFolder(), weightsPath);
    }
    final java.io.File finalTargetFile = targetFile;

    return CompletableFuture.supplyAsync(
            () -> {
              try {
                List<dev.redbeastsam.vibesindev.cache.TrackCache.TrainingSample> samples =
                    plugin.cache().getLabeledTrainingSamples(retentionDays, 5000);
                if (samples == null || samples.size() < minRequired) {
                  int count = samples != null ? samples.size() : 0;
                  return new LearnedRanker.TrainingResult(
                      false,
                      count,
                      0.0,
                      "Need at least " + minRequired + " labeled outcomes (have " + count + ").");
                }
                return engine.learnedRanker().trainFromSamples(samples, finalTargetFile);
              } finally {
                rankerTrainingInFlight.set(false);
              }
            });
  }

  @Deprecated
  public void recordSkip(UUID playerUuid, Track track) {
    recordOutcome(playerUuid, track, 0, 0, Outcome.SKIPPED_EARLY);
  }

  // =========================================================
  // AUTOPLAY TOGGLES
  // =========================================================

  public boolean isAutoplayEnabled(UUID playerUuid) {
    Boolean override = autoplayStates.get(playerUuid);
    if (override != null) return override;
    return (plugin.network() != null) ? plugin.network().getAutoplay(playerUuid) : true;
  }

  public void setAutoplay(UUID playerUuid, boolean enabled) {
    autoplayStates.put(playerUuid, enabled);
    if (plugin.network() != null) {
      plugin.network().setAutoplay(playerUuid, enabled);
    }
  }

  public boolean isPartyAutoplayEnabled(UUID partyUuid) {
    if (partyUuid == null) return true;
    MusicParty party = (plugin.parties() != null) ? plugin.parties().getParty(partyUuid) : null;
    if (party != null) {
      return party.isAutoplay();
    }
    return partyAutoplayStates.getOrDefault(partyUuid, true);
  }

  public void setPartyAutoplay(UUID partyUuid, boolean enabled) {
    if (partyUuid == null) return;
    partyAutoplayStates.put(partyUuid, enabled);
    MusicParty party = (plugin.parties() != null) ? plugin.parties().getParty(partyUuid) : null;
    if (party != null) {
      party.setAutoplay(enabled);
    }
  }

  // =========================================================
  // CORE RECOMMENDATION
  // =========================================================

  /**
   * Predicts the next ranked list of candidate tracks (up to 3) using multi-objective scoring,
   * diversity-maximizing greedy MMR, and temperature-weighted softmax selection with relaxation
   * ladder.
   */
  public CompletableFuture<List<RankedPick>> getOrPredictNextRanked(UUID playerUuid, Track seed) {
    if (playerUuid == null) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }

    // Check if player is in a party: if so, compute Spotify Blend centroid
    MusicParty party =
        (plugin.parties() != null) ? plugin.parties().getPartyByPlayer(playerUuid) : null;
    PlayerTasteProfile profile;

    if (party != null && party.getMemberCount() > 1) {
      List<PlayerTasteProfile> memberProfiles = new ArrayList<>();
      List<UUID> members = new ArrayList<>(party.getMembers());
      for (UUID memberId : members) {
        memberProfiles.add(getOrCreateProfile(memberId));
      }

      boolean rotateLeader =
          plugin != null
              && plugin.getConfig() != null
              && plugin.getConfig().getBoolean("recommendations.party.rotate-leader", false);
      int interval =
          plugin != null && plugin.getConfig() != null
              ? plugin.getConfig().getInt("recommendations.party.rotate-leader-interval", 3)
              : 3;
      if (interval <= 0) interval = 3;

      java.util.concurrent.atomic.AtomicInteger counter =
          partyPickCounters.computeIfAbsent(
              party.getPartyId(), k -> new java.util.concurrent.atomic.AtomicInteger(0));
      int pickNum = counter.get();

      if (rotateLeader && ((pickNum + 1) % interval == 0) && !memberProfiles.isEmpty()) {
        int leaderIndex = (pickNum / interval) % memberProfiles.size();
        profile = memberProfiles.get(leaderIndex);
      } else {
        profile = PlayerTasteProfile.blend(party.getPartyId(), memberProfiles);
        applyConfig(profile);
      }
    } else {
      profile = getOrCreateProfile(playerUuid);
      checkAndSendColdStartHint(playerUuid, profile);
    }

    UUID targetUuid =
        (party != null && party.getMemberCount() > 1) ? party.getPartyId() : playerUuid;
    SessionContext sessionContext = getOrCreateSessionContext(targetUuid);
    if (contextSampler != null) {
      sessionContext.setMinecraftContext(contextSampler.sample(playerUuid));
    }
    CompletableFuture<List<RankedPick>> future =
        (engine != null)
            ? engine.recommendNextRanked(seed, profile, sessionContext)
            : CompletableFuture.completedFuture(Collections.emptyList());
    if (future == null) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    return future;
  }

  // =========================================================
  // COLD START ACTION BAR HINT (Task 4.4)
  // =========================================================

  private final Set<UUID> sessionSpotifyHinted = ConcurrentHashMap.newKeySet();

  public boolean hasSentColdStartHint(UUID playerUuid) {
    return sessionSpotifyHinted.contains(playerUuid);
  }

  public void checkAndSendColdStartHint(UUID playerUuid, PlayerTasteProfile profile) {
    if (playerUuid == null || profile == null) return;
    if (!sessionSpotifyHinted.contains(playerUuid) && profile.isColdStart()) {
      boolean hasSpotify =
          plugin != null
              && plugin.spotify() != null
              && plugin.spotify().hasUserAuthorization(playerUuid);
      if (!hasSpotify) {
        sessionSpotifyHinted.add(playerUuid);
        if (org.bukkit.Bukkit.getServer() != null) {
          Player player = org.bukkit.Bukkit.getPlayer(playerUuid);
          if (player != null && player.isOnline()) {
            String tip =
                ChatColor.GOLD
                    + "Tip: Connect your Spotify with "
                    + ChatColor.YELLOW
                    + "/music spotify login "
                    + ChatColor.GOLD
                    + "for personalized autoplay!";
            player.spigot().sendMessage(ChatMessageType.ACTION_BAR, TextComponent.fromLegacy(tip));
          }
        }
      }
    }
  }

  // =========================================================
  // SESSION CONTEXT
  // =========================================================

  private final Map<UUID, SessionContext> sessionContexts = new ConcurrentHashMap<>();
  private final Map<UUID, java.util.concurrent.atomic.AtomicInteger> partyPickCounters =
      new ConcurrentHashMap<>();

  public SessionContext getOrCreateSessionContext(UUID targetUuid) {
    if (targetUuid == null) return new SessionContext();
    return sessionContexts.computeIfAbsent(targetUuid, k -> new SessionContext());
  }

  // =========================================================
  // EXPLAINABILITY & LAST PICKS
  // =========================================================

  private final Map<UUID, RankedPick> lastAutoplayPicks = new ConcurrentHashMap<>();

  public void setLastAutoplayPick(UUID targetUuid, RankedPick pick) {
    if (targetUuid == null || pick == null) return;
    lastAutoplayPicks.put(targetUuid, pick);
  }

  public RankedPick getLastAutoplayPick(UUID targetUuid) {
    if (targetUuid == null) return null;
    return lastAutoplayPicks.get(targetUuid);
  }

  // =========================================================
  // LIFECYCLE
  // =========================================================

  public synchronized void saveProfile(UUID playerUuid) {
    if (playerUuid == null || plugin == null || plugin.cache() == null) return;
    PlayerTasteProfile profile = tasteProfiles.get(playerUuid);
    if (profile == null) return;
    enqueueSave(playerUuid, profile);
  }

  private CompletableFuture<Void> enqueueSave(UUID playerUuid, PlayerTasteProfile profile) {
    CompletableFuture<Void> ready = profileLoads.get(playerUuid);
    if (ready == null) return CompletableFuture.completedFuture(null);
    CompletableFuture<Void> chained =
        saveChains.compute(
            playerUuid,
            (k, prev) -> {
              CompletableFuture<Void> base =
                  (prev != null) ? prev : CompletableFuture.completedFuture(null);
              return base.handle((v, ex) -> null)
                  .thenCompose(ignored -> ready)
                  .thenRunAsync(() -> saveProfileToCache(playerUuid, profile));
            });
    chained.whenComplete((v, ex) -> saveChains.remove(playerUuid, chained));
    return chained;
  }

  public void saveProfileSync(UUID playerUuid) {
    if (playerUuid == null || plugin == null || plugin.cache() == null) return;
    CompletableFuture<Void> save;
    synchronized (this) {
      PlayerTasteProfile profile = tasteProfiles.get(playerUuid);
      if (profile == null) return;
      save = enqueueSave(playerUuid, profile);
    }
    save.join();
  }

  private void saveProfileToCache(UUID playerUuid, PlayerTasteProfile profile) {
    if (playerUuid == null || profile == null || plugin == null || plugin.cache() == null) return;
    plugin
        .cache()
        .saveTasteProfile(
            playerUuid,
            profile.exportAffinitiesJson(),
            profile.exportGenresJson(),
            profile.exportDislikesJson(),
            profile.exportLineageJson(),
            profile.getLastSyncTimestamp(),
            profile.exportGenreMassJson(),
            profile.exportAffinityTimestampsJson(),
            profile.getExploreRatio());
  }

  void awaitPendingSaves(long timeout, TimeUnit unit) {
    if (saveChains.isEmpty()) return;
    CompletableFuture<?>[] pending = saveChains.values().toArray(new CompletableFuture<?>[0]);
    if (pending.length == 0) return;
    try {
      CompletableFuture.allOf(pending).get(timeout, unit);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception ignored) {
    }
  }

  public void saveAll() {
    for (UUID uuid : tasteProfiles.keySet()) {
      saveProfileSync(uuid);
    }
  }

  public void shutdown() {
    tasteProfiles.keySet().forEach(this::saveProfile);
    awaitPendingSaves(5, TimeUnit.SECONDS);
    if (engine != null) {
      engine.shutdown();
    }
    if (genreResolver != null) {
      genreResolver.shutdown();
    }
    if (enricher != null) {
      enricher.shutdown();
    }
  }

  public synchronized void onPlayerQuit(UUID playerUuid) {
    if (playerUuid == null) return;
    PlayerTasteProfile profile = tasteProfiles.remove(playerUuid);
    autoplayStates.remove(playerUuid);
    sessionContexts.remove(playerUuid);
    sessionSpotifyHinted.remove(playerUuid);
    activePicks.remove(playerUuid);
    lastAutoplayPicks.remove(playerUuid);
    lastFamiliarSyncAt.remove(playerUuid);

    if (contextSampler != null) {
      contextSampler.onPlayerQuit(playerUuid);
    }
    if (profile != null) {
      enqueueSave(playerUuid, profile);
    }
    profileLoads.remove(playerUuid);
  }

  // =========================================================
  // SPOTIFY FAMILIAR TRACK REFRESH
  // =========================================================

  public boolean isSpotifyFamiliarEnabled() {
    if (plugin == null || plugin.getConfig() == null) return true;
    return plugin.getConfig().getBoolean("recommendations.spotify-familiar.enabled", true);
  }

  private int getPositiveOrConfiguredInt(String key, int defaultValue) {
    if (plugin == null || plugin.getConfig() == null) return defaultValue;
    org.bukkit.configuration.file.FileConfiguration config = plugin.getConfig();
    if (config.contains(key)) {
      return Math.max(0, config.getInt(key, defaultValue));
    }
    int val = config.getInt(key, defaultValue);
    return (val > 0) ? val : defaultValue;
  }

  public int getSpotifyFamiliarSavedTracksLimit() {
    return getPositiveOrConfiguredInt(
        "recommendations.spotify-familiar.saved-tracks-limit", 100);
  }

  public int getSpotifyFamiliarRefreshHours() {
    return getPositiveOrConfiguredInt("recommendations.spotify-familiar.refresh-hours", 24);
  }

  public CompletableFuture<Void> refreshSpotifyFamiliarIfNeeded(UUID playerUuid) {
    return refreshSpotifyFamiliarIfNeeded(
        playerUuid, playerUuid != null ? tasteProfiles.get(playerUuid) : null);
  }

  public CompletableFuture<Void> refreshSpotifyFamiliarIfNeeded(
      UUID playerUuid, PlayerTasteProfile profile) {
    if (playerUuid == null || plugin == null || plugin.spotify() == null) {
      return CompletableFuture.completedFuture(null);
    }
    if (!isSpotifyFamiliarEnabled()) {
      return CompletableFuture.completedFuture(null);
    }
    dev.redbeastsam.vibesindev.spotify.SpotifyClient spotify = plugin.spotify();
    if (!spotify.hasUserAuthorization(playerUuid)) {
      return CompletableFuture.completedFuture(null);
    }

    long now = clock.millis();
    int refreshHours = getSpotifyFamiliarRefreshHours();
    long refreshMs = refreshHours * 3600_000L;
    long profileLastSync = (profile != null) ? profile.getLastSyncTimestamp() : 0L;

    boolean[] shouldRun = {false};
    lastFamiliarSyncAt.compute(
        playerUuid,
        (id, prev) -> {
          long prevSync = Math.max(prev != null ? prev : 0L, profileLastSync);
          if (prevSync > 0L && refreshMs > 0L && (now - prevSync) < refreshMs) {
            return prev;
          }
          shouldRun[0] = true;
          return now;
        });
    if (!shouldRun[0]) {
      return CompletableFuture.completedFuture(null);
    }

    int savedLimit = getSpotifyFamiliarSavedTracksLimit();
    CompletableFuture<List<Track>> stTop =
        safeTrackListFuture(spotify.fetchUserTopTracks(playerUuid, "short_term", 50));
    CompletableFuture<List<Track>> mtTop =
        safeTrackListFuture(spotify.fetchUserTopTracks(playerUuid, "medium_term", 50));
    CompletableFuture<List<Track>> saved =
        (savedLimit > 0)
            ? safeTrackListFuture(spotify.fetchUserSavedTracks(playerUuid, savedLimit))
            : CompletableFuture.completedFuture(Collections.emptyList());
    CompletableFuture<List<Track>> recent =
        safeTrackListFuture(spotify.fetchUserRecentlyPlayed(playerUuid, 50));

    return CompletableFuture.allOf(stTop, mtTop, saved, recent)
        .thenRun(
            () -> {
              if (plugin.cache() == null) return;
              List<Track> st = stTop.getNow(Collections.emptyList());
              List<Track> mt = mtTop.getNow(Collections.emptyList());
              List<Track> sv = saved.getNow(Collections.emptyList());
              List<Track> rc = recent.getNow(Collections.emptyList());

              if (st != null && !st.isEmpty()) {
                plugin.cache().savePlayerSpotifyTracks(playerUuid, "top_short", st);
              }
              if (mt != null && !mt.isEmpty()) {
                plugin.cache().savePlayerSpotifyTracks(playerUuid, "top_medium", mt);
              }
              if (sv != null && !sv.isEmpty()) {
                List<Track> capped =
                    (savedLimit > 0 && sv.size() > savedLimit)
                        ? sv.subList(0, savedLimit)
                        : sv;
                plugin.cache().savePlayerSpotifyTracks(playerUuid, "saved", capped);
              }
              if (rc != null && !rc.isEmpty()) {
                plugin.cache().savePlayerSpotifyTracks(playerUuid, "recent", rc);
              }
            })
        .exceptionally(
            ex -> {
              lastFamiliarSyncAt.remove(playerUuid, now);
              if (plugin.getLogger() != null) {
                plugin
                    .getLogger()
                    .warning(
                        "[VibesInDev] Failed to refresh Spotify familiar tracks: "
                            + ex.getMessage());
              }
              return null;
            });
  }

  private static CompletableFuture<List<Track>> safeTrackListFuture(
      CompletableFuture<List<Track>> future) {
    return (future != null) ? future : CompletableFuture.completedFuture(Collections.emptyList());
  }

  public void onPartyDisband(UUID partyUuid) {
    partyAutoplayStates.remove(partyUuid);
    sessionContexts.remove(partyUuid);
    partyPickCounters.remove(partyUuid);
    activePicks.remove(partyUuid);
    lastAutoplayPicks.remove(partyUuid);
  }

  private void loadConfiguredLineages() {
    org.bukkit.configuration.ConfigurationSection sec =
        (plugin != null && plugin.getConfig() != null)
            ? plugin.getConfig().getConfigurationSection("recommendations.lineage")
            : null;
    if (sec != null) {
      for (String hub : sec.getKeys(false)) {
        List<String> members = sec.getStringList(hub);
        for (String m : members) {
          PlayerTasteProfile.registerGlobalLineage(hub, m);
        }
      }
    }
    if (plugin != null && plugin.cache() != null) {
      List<dev.redbeastsam.vibesindev.cache.TrackCache.ArtistRelation> dbRelations =
          plugin.cache().getAllArtistRelations();
      if (dbRelations != null && !dbRelations.isEmpty()) {
        PlayerTasteProfile.loadGlobalLineage(dbRelations);
      }
    }
  }
}
