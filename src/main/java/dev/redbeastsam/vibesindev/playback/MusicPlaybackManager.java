package dev.redbeastsam.vibesindev.playback;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.recommendation.RankedPick;
import dev.redbeastsam.vibesindev.recommendation.RecommendationManager;
import dev.redbeastsam.vibesindev.util.RateLimiter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

public final class MusicPlaybackManager {
  private final VibesInDevPlugin plugin;
  private final PlaybackMessaging messaging;
  private final TrackPreparationCoordinator preparationCoordinator;

  /*
   * Used to prevent an old asynchronous download/stream
   * from starting after the player has already skipped/stopped.
   */
  private final ConcurrentMap<UUID, Long> generations = new ConcurrentHashMap<>();

  /*
   * Party playback generations prevent an old party preparation
   * from starting after the party has been stopped/skipped.
   */
  private final ConcurrentMap<UUID, Long> partyGenerations = new ConcurrentHashMap<>();

  /*
   * party UUID -> members that have reported the current track finished.
   */
  private final ConcurrentMap<UUID, Set<UUID>> partyCompletions = new ConcurrentHashMap<>();

  /*
   * party UUID -> members that were actually started on the current party track.
   */
  private final ConcurrentMap<UUID, Set<UUID>> partyExpectedCompletions = new ConcurrentHashMap<>();

  /*
   * target UUID (player or party) -> active playback session.
   */
  private final ConcurrentMap<UUID, PlaybackSession> sessions = new ConcurrentHashMap<>();

  private record Prediction(String seed, Set<UUID> listeners, CompletableFuture<List<RankedPick>> picks) {}
  private final ConcurrentMap<UUID, Prediction> predictions = new ConcurrentHashMap<>();
  // Protocol v1 uses 1 for playing, independent of the enum's declaration order.
  static final byte SYNC_PLAYING = 1;

  private final RateLimiter requestRateLimiter;

  public MusicPlaybackManager(VibesInDevPlugin plugin) {
    this.plugin = plugin;
    this.messaging = new PlaybackMessaging(plugin);
    this.preparationCoordinator = new TrackPreparationCoordinator(plugin);
    this.requestRateLimiter =
        new RateLimiter(plugin.getConfig().getInt("limits.requests-per-minute", 10));

    plugin
        .getServer()
        .getScheduler()
        .runTaskTimerAsynchronously(plugin, requestRateLimiter::cleanup, 1200L, 1200L);

    if (plugin.getConfig().getBoolean("playback.synchronization.enabled", true)) {
      long intervalTicks =
          plugin.getConfig().getLong("playback.synchronization.position-sync-interval-ms", 5000)
              / 50;

      plugin
          .getServer()
          .getScheduler()
          .runTaskTimer(
              plugin,
              () -> {
                for (Player player : plugin.getServer().getOnlinePlayers()) {
                  if (player == null) {
                    continue;
                  }
                  if (plugin.network().isPlaying(player)) {
                    MusicParty party = getParty(player);
                    PlaybackSession session =
                        (party != null)
                            ? sessions.get(party.getPartyId())
                            : sessions.get(player.getUniqueId());

                    if (session != null && session.getState() == PlaybackState.PLAYING) {
                      plugin
                          .network()
                          .sync(
                              player,
                              session.getSessionId(),
                              session.getTrack().id(),
                              SYNC_PLAYING,
                              session.getPositionMs());
                    }
                  }
                }
              },
              Math.max(1L, intervalTicks),
              Math.max(1L, intervalTicks));
    }

    // Gapless playback + stalled party track watchdog (every 5s)
    plugin
        .getServer()
        .getScheduler()
        .runTaskTimer(
            plugin,
            () -> {
              checkPartyCompletionWatchdog();
              checkPreloadWatchdog();
            },
            100L,
            100L);
  }

  public PlaybackSession getSession(UUID targetId) {
    return sessions.get(targetId);
  }

  void checkPreloadWatchdog() {
    if (!plugin.getConfig().getBoolean("playback.preload-next", true)) {
      return;
    }

    if (plugin.parties() != null) {
      for (MusicParty party : plugin.parties().getAllParties()) {
        Track current = party.getCurrentTrack();
        if (current != null
            && !party.isPaused()
            && shouldPreloadTarget(party.getPartyId(), current)) {
          boolean autoplay =
              plugin.recommendations() != null
                  && plugin.recommendations().isPartyAutoplayEnabled(party.getPartyId());
          preloadNextOrAutoplay(
              party.getPartyId(), party.peekNext(), autoplay, party.getOwner(), current, Set.copyOf(party.getMembers()));
        }
      }
    }

    for (Player player : plugin.getServer().getOnlinePlayers()) {
      if (player == null || getParty(player) != null) {
        continue;
      }
      UUID uuid = player.getUniqueId();
      if (plugin.network().isPlaying(player) && !plugin.network().isPaused(player)) {
        Track current = plugin.queues().current(uuid);
        if (current != null && shouldPreloadTarget(uuid, current)) {
          boolean autoplay =
              plugin.recommendations() != null
                  && plugin.recommendations().isAutoplayEnabled(uuid);
          preloadNextOrAutoplay(
              uuid, plugin.queues().peekNext(uuid, current, true), autoplay, uuid, current, Set.of(uuid));
        }
      }
    }
  }

  private boolean shouldPreloadTarget(UUID targetId, Track current) {
    // Position-aware preload: only preload when within the configured remaining
    // percent of the track's duration (or last 30 seconds, whichever is larger)
    // to avoid wasting bandwidth by preloading at the very start of a long track.
    PlaybackSession session = getSession(targetId);
    if (session != null && current.durationSeconds() > 0) {
      int rawPct =
          plugin.getConfig() != null
              ? plugin.getConfig().getInt("recommendations.preload-threshold-pct", 15)
              : 15;
      int clampedPct = Math.max(1, Math.min(95, rawPct));
      long remainingMs = (current.durationSeconds() * 1000L) - session.getPositionMs();
      long thresholdMs =
          Math.max(30_000L, (long) (current.durationSeconds() * 1000L * (clampedPct / 100.0)));
      return remainingMs <= thresholdMs;
    }
    return true;
  }

  private void preloadNextOrAutoplay(
      UUID targetId, Track next, boolean autoplayEnabled, UUID seedPlayerId, Track current, Set<UUID> listeners) {
    if (next != null) {
      preparationCoordinator.preloadIfNeeded(next, targetId);
    } else if (autoplayEnabled && plugin.recommendations() != null && current != null) {
      Prediction previous = predictions.get(targetId);
      if (current.id() == null || (previous != null && current.id().equals(previous.seed())
          && previous.listeners().equals(listeners))) return;
      var future = plugin.recommendations().getOrPredictNextRanked(seedPlayerId, current);
      if (future == null) return;
      Prediction prediction = new Prediction(current.id(), listeners, future);
      predictions.put(targetId, prediction);
      future.thenAccept(picks -> {
        if (picks == null || picks.isEmpty()) return;
        runSync(() -> {
          if (predictions.get(targetId) == prediction) {
            preparationCoordinator.preloadIfNeeded(picks.getFirst().track(), targetId);
          }
        });
      });
    }
  }

  private void preloadNextIfConfigured(Track next, UUID ownerId) {
    if (next != null && plugin.getConfig().getBoolean("playback.preload-next", true)) {
      preparationCoordinator.preloadIfNeeded(next, ownerId);
    }
  }

  public void playInput(Player player, String input) {
    /*
     * If the player is in a music party, normal /music play
     * automatically controls the party.
     */
    handlePlayInput(player, input, getParty(player) != null);
  }

  private void handlePlayInput(Player player, String input, boolean partyMode) {
    if (!requestRateLimiter.tryAcquire(player.getUniqueId())) {
      messaging.sendRateLimited(player);
      return;
    }

    if (input == null || input.isBlank()) {
      messaging.sendBlankInput(player);
      return;
    }

    if (partyMode && getParty(player) == null) {
      messaging.sendPartyNotInParty(player);
      return;
    }

    plugin.metrics().incrementTracksRequested();
    resolveAndPlayInput(player, input.trim(), partyMode);
  }

  private boolean validateSpotifyPermission(Player player, String trimmedInput) {
    String lower = trimmedInput.toLowerCase();
    if (lower.contains("spotify.com") || lower.startsWith("spotify:")) {
      if (lower.contains("/playlist")
          || lower.contains("/album")
          || lower.contains(":playlist:")
          || lower.contains(":album:")) {
        if (!player.hasPermission("vibesindev.spotify.playlist")) {
          messaging.sendSpotifyPermissionDenied(player, true);
          return false;
        }
      } else {
        if (!player.hasPermission("vibesindev.spotify")) {
          messaging.sendSpotifyPermissionDenied(player, false);
          return false;
        }
      }
    }
    return true;
  }

  private void resolveAndPlayInput(Player player, String trimmed, boolean party) {
    if (!validateSpotifyPermission(player, trimmed)) {
      return;
    }

    boolean link = isUrl(trimmed);
    messaging.sendSearching(player, link);
    if (link) {
      plugin
          .sources()
          .resolve(trimmed)
          .thenAccept(tracks -> runSync(() -> playResolvedTracks(player, tracks, party, null)))
          .exceptionally(
              error -> {
                sendResolveError(player, error);
                return null;
              });

      return;
    }

    plugin
        .ytDlp()
        .search(trimmed)
        .thenAccept(
            track ->
                runSync(
                    () -> {
                      if (!player.isOnline()) {
                        return;
                      }
                      if (track == null) messaging.sendNoTracksFound(player, party);
                      else playResolvedTracks(player, List.of(track), party, null);
                    }))
        .exceptionally(
            error -> {
              sendResolveError(player, error);
              return null;
            });
  }

  /**
   * Starts the first resolved track and queues the remaining tracks.
   *
   * <p>This is used for playlists from any supported source.
   */
  private void playResolvedTracks(
      Player player, List<Track> tracks, boolean partyMode, String playlistName) {
    if (!player.isOnline()) return;
    if (tracks == null || tracks.isEmpty()) {
      messaging.sendNoTracksFound(player, partyMode);
      return;
    }
    MusicParty party = partyMode ? getParty(player) : null;
    if (partyMode && party == null) {
      messaging.sendPartyNotInParty(player);
      return;
    }
    Track first = tracks.getFirst();
    int queued = 0;
    int requested = tracks.size();
    try {
      if (startOrQueue(player, first, party)) queued++;
      else requested--;
      for (int i = 1; i < tracks.size(); i++) {
        if (party != null) party.enqueue(tracks.get(i));
        else plugin.queues().enqueue(player.getUniqueId(), tracks.get(i));
        queued++;
      }
    } catch (IllegalStateException full) {
      sendQueueFullMessage(player, queued, requested, partyMode);
      return;
    }
    if (queued == 0) return;
    if (tracks.size() == 1 && playlistName == null) {
      messaging.sendAddedToQueue(player, first, partyMode);
    } else {
      messaging.sendQueuedCount(player, queued, partyMode, playlistName);
    }
  }

  /** Returns true when the track was queued behind an existing stream. */
  private boolean startOrQueue(Player player, Track track, MusicParty party) {
    if (party != null) {
      if (party.getCurrentTrack() != null) {
        party.enqueue(track);
        preloadNextIfConfigured(party.peekNext(), party.getPartyId());
        return true;
      }
      startPartyTrack(player, party, track);
      return false;
    }
    UUID uuid = player.getUniqueId();
    PlaybackSession active = sessions.get(uuid);
    if (plugin.network().isPlaying(player)
        || (active != null && active.getState() == PlaybackState.PREPARING)) {
      plugin.queues().enqueue(uuid, track);
      preloadNextIfConfigured(
          plugin.queues().peekNext(uuid, plugin.queues().current(uuid), true), uuid);
      return true;
    }
    startTrack(player, track);
    return false;
  }

  /** Play immediately if nothing is playing. Otherwise add the track to the queue. */
  public void play(Player player, Track track) {
    if (player != null && track != null && startOrQueue(player, track, null)) {
      messaging.sendAddedToQueue(player, track, false);
    }
  }

  /** Always play this track immediately. */
  public void playNow(Player player, Track track) {
    Track current = plugin.queues().current(player.getUniqueId());
    if (current != null) {
      PlaybackSession curSession = getSession(player.getUniqueId());
      long playedMs = curSession != null ? curSession.getPositionMs() : 0L;
      if (plugin.recommendations() != null) {
        plugin
            .recommendations()
            .recordOutcome(
                player.getUniqueId(),
                current,
                playedMs,
                current.durationMs(),
                RecommendationManager.Outcome.MANUAL_STOP);
      }
      plugin.queues().addHistory(player.getUniqueId(), current);
    }

    stopCurrentOnly(player);

    startTrack(player, track);
  }

  /** Skip the current track and play the next queued track. */
  public void next(Player player) {
    UUID uuid = player.getUniqueId();

    Track current = plugin.queues().current(uuid);

    predictions.remove(uuid);
    // Record outcome signal for skipped track
    PlaybackSession curSession = getSession(uuid);
    long playedMs = curSession != null ? curSession.getPositionMs() : 0L;
    long durMs = current != null ? current.durationMs() : 0L;
    RecommendationManager.Outcome outcome = classifySkipOutcome(playedMs, durMs);
    if (current != null && plugin.recommendations() != null) {
      plugin.recommendations().recordOutcome(uuid, current, playedMs, durMs, outcome);
    }

    Track next = plugin.queues().advance(uuid, current, false);

    if (current != null) {
      plugin.queues().addHistory(uuid, current, outcome);
    }

    if (next == null) {
      if (plugin.recommendations() != null
          && plugin.recommendations().isAutoplayEnabled(uuid)
          && current != null) {
        stopCurrentOnly(player);
        messaging.sendAutoplayFinding(player);
        playNextAutoplay(player, null, current);
        return;
      }

      stopCurrentOnly(player);
      plugin.queues().setCurrent(uuid, null);
      messaging.sendNoNextTrack(player, false);
      return;
    }

    stopCurrentOnly(player);

    startTrack(player, next);
  }

  /** Return to the previously played track. */
  public void previous(Player player) {
    UUID uuid = player.getUniqueId();
    handlePrevious(
        player,
        false,
        plugin.queues().current(uuid),
        getSession(uuid),
        () -> plugin.queues().previous(uuid),
        track -> plugin.queues().pushFront(uuid, track),
        () -> seek(player, 0L),
        () -> stopCurrentOnly(player),
        track -> startTrack(player, track));
  }

  public void pause(Player player) {
    setSoloPaused(player, true);
  }

  public void resume(Player player) {
    setSoloPaused(player, false);
  }

  private void setSoloPaused(Player player, boolean pause) {
    if (!plugin.network().isPlaying(player) || plugin.network().isPaused(player) == pause) {
      return;
    }
    if (pause) {
      plugin.network().pause(player);
    } else {
      plugin.network().resume(player);
    }
    PlaybackSession session = sessions.get(player.getUniqueId());
    if (session != null) {
      session.setState(pause ? PlaybackState.PAUSED : PlaybackState.PLAYING);
      if (pause) {
        messaging.sendPaused(player, session.getTrack());
      } else {
        messaging.sendResumed(player, session.getTrack());
      }
    }
  }

  public void seek(Player player, long positionMs) {
    if (!plugin.network().isPlaying(player)) {
      return;
    }

    long clampedPos = Math.max(0L, positionMs);
    PlaybackSession session = sessions.get(player.getUniqueId());
    if (session != null) {
      if (session.getTrack().durationMs() > 0) clampedPos = Math.min(clampedPos, session.getTrack().durationMs());
      session.seek(clampedPos);
      plugin.network().seek(player, clampedPos);
      messaging.sendSeeked(player, clampedPos);
    }
  }

  /** Stop playback and clear the queue while preserving playback history. */
  public void stop(Player player) {
    UUID uuid = player.getUniqueId();
    predictions.remove(uuid);
    Track current = plugin.queues().current(uuid);
    if (current != null) {
      plugin.queues().addHistory(uuid, current);
    }

    invalidate(player);
    plugin.network().stop(player);
    plugin.queues().clearQueue(uuid);
    plugin.queues().setCurrent(uuid, null);
    clearPreloadOwnerAndCancelUnused(uuid);
    messaging.sendStopped(player, false);
  }

  /** Called when the network streamer reports a natural end of a track. */
  public void onTrackFinished(Player player, UUID streamId, Track track) {
    /*
     * Party streams are coordinated separately. Do not let a
     * party member's completion advance that player's personal queue.
     */
    MusicParty party = getParty(player);

    if (party != null
        && party.getCurrentTrack() != null
        && party.getCurrentTrack().id().equals(track.id())) {
      onPartyTrackFinished(player, streamId, track);
      return;
    }

    UUID uuid = player.getUniqueId();

    plugin.network().sendStop(player, streamId);

    Track current = plugin.queues().current(uuid);

    // Ignore stale stream completions.
    if (current == null || !current.id().equals(track.id())) {
      return;
    }

    plugin.metrics().incrementTracksCompleted();
    plugin.queues().addHistory(uuid, track, RecommendationManager.Outcome.COMPLETED);

    PlaybackSession session = sessions.get(uuid);
    if (session != null && session.getTrack().id().equals(track.id())) {
      session.setState(PlaybackState.COMPLETED);
    }

    if (plugin.recommendations() != null) {
      long durMs = track.durationMs();
      plugin
          .recommendations()
          .recordOutcome(
              uuid, track, durMs, durMs, RecommendationManager.Outcome.COMPLETED);
    }

    Track next = plugin.queues().advance(uuid, track, true);

    if (next == null) {
      // Autoplay: if enabled, ask the RecommendationManager for the next track
      if (plugin.recommendations() != null && plugin.recommendations().isAutoplayEnabled(uuid)) {
        playNextAutoplay(player, null, track);
        return; // Don't clear current yet — wait for async recommendation
      }

      plugin.queues().setCurrent(uuid, null);
      return;
    }

    startTrack(player, next);
  }

  // ============================================================
  // PARTY PLAYBACK
  // ============================================================

  public void playPartyInput(Player player, String input) {
    handlePlayInput(player, input, true);
  }

  public void playParty(Player player, Track track) {
    if (player == null || track == null) {
      return;
    }

    MusicParty party = getParty(player);
    if (party == null) {
      messaging.sendPartyNotInParty(player);
      return;
    }

    if (startOrQueue(player, track, party)) messaging.sendAddedToQueue(player, track, true);
  }

  public void partyPause(Player player) {
    setPartyPaused(player, true);
  }

  public void partyResume(Player player) {
    setPartyPaused(player, false);
  }

  private void setPartyPaused(Player player, boolean pause) {
    MusicParty party = requireOwnedParty(player);
    if (party == null) {
      return;
    }
    if (party.getCurrentTrack() == null) {
      messaging.sendPartyNothingPlaying(player);
      return;
    }
    if (party.isPaused() == pause) {
      if (pause) {
        messaging.sendPartyAlreadyPaused(player);
      } else {
        messaging.sendPartyAlreadyPlaying(player);
      }
      return;
    }

    forEachSupportedOnlineMember(
        party,
        target -> {
          if (pause) {
            plugin.network().pause(target);
          } else {
            plugin.network().resume(target);
          }
        });
    party.setPaused(pause);

    PlaybackSession session = sessions.get(party.getPartyId());
    if (session != null) {
      session.setState(pause ? PlaybackState.PAUSED : PlaybackState.PLAYING);
    }

    messaging.sendPartyPauseState(party, pause);
  }

  public void partySeek(Player player, long positionMs) {
    MusicParty party = requireOwnedParty(player);
    if (party == null) {
      return;
    }

    if (party.getCurrentTrack() == null) {
      messaging.sendPartyNothingPlaying(player);
      return;
    }

    PlaybackSession session = sessions.get(party.getPartyId());
    if (session == null) {
      return;
    }
    if (session.getState() == PlaybackState.PREPARING) {
      player.sendMessage(ChatColor.YELLOW + "Party track is still loading. Please wait a moment.");
      return;
    }
    if (session.getState() != PlaybackState.PLAYING && session.getState() != PlaybackState.PAUSED) {
      return;
    }

    long duration = session.getTrack().durationMs();
    long clampedPos = Math.clamp(positionMs, 0L, duration > 0 ? duration : Long.MAX_VALUE);
    session.seek(clampedPos);
    forEachSupportedOnlineMember(party, target -> plugin.network().seek(target, clampedPos));
    messaging.broadcastPartySeeked(party, player, clampedPos);
  }

  public void partyStop(Player player) {
    MusicParty party = requireOwnedParty(player);
    if (party == null) {
      return;
    }

    stopPartyPlayback(party);
    messaging.sendStopped(player, true);
  }

  public void partyNext(Player player) {
    MusicParty party = requireOwnedParty(player);
    if (party == null) {
      return;
    }

    Track current = party.getCurrentTrack();
    if (current != null && plugin.recommendations() != null) {
      PlaybackSession curSession = sessions.get(party.getPartyId());
      long playedMs = curSession != null ? curSession.getPositionMs() : 0L;
      long durMs = current.durationMs();
      RecommendationManager.Outcome outcome = classifySkipOutcome(playedMs, durMs);
      predictions.remove(party.getPartyId());
      Set<UUID> started = new HashSet<>(partyExpectedCompletions.getOrDefault(party.getPartyId(), Set.of()));
      started.retainAll(party.getMembers());
      plugin.recommendations().recordPartyOutcome(party.getPartyId(), started, current, playedMs, durMs, outcome);
    }
    if (current != null) {
      party.addHistory(current);
    }

    Track next = party.advance(false);

    if (next == null) {
      if (plugin.recommendations() != null
          && plugin.recommendations().isPartyAutoplayEnabled(party.getPartyId())
          && current != null) {
        partyGenerations.merge(party.getPartyId(), 1L, Long::sum);
        stopPartyStreams(party);
        markStoppingAndCancelUnusedPrep(sessions.get(party.getPartyId()));
        messaging.broadcastPartyAutoplayFinding(party);
        playNextAutoplay(player, party, current);
        return;
      }

      stopPartyPlayback(party);
      messaging.sendNoNextTrack(player, true);
      return;
    }

    stopPartyStreams(party);
    startPartyTrack(player, party, next);
  }

  public void partyPrevious(Player player) {
    MusicParty party = requireOwnedParty(player);
    if (party == null) {
      return;
    }
    handlePrevious(
        player,
        true,
        party.getCurrentTrack(),
        sessions.get(party.getPartyId()),
        party::previous,
        party::pushFront,
        () -> partySeek(player, 0L),
        () -> stopPartyStreams(party),
        track -> startPartyTrack(player, party, track));
  }

  private void handlePrevious(
      Player player,
      boolean partyMode,
      Track current,
      PlaybackSession session,
      Supplier<Track> popPrev,
      Consumer<Track> pushFront,
      Runnable restart,
      Runnable stopStreams,
      Consumer<Track> startTrack) {
    if (session != null && session.getPositionMs() > 3000L && current != null) {
      restart.run();
      return;
    }
    Track previous = popPrev.get();
    if (previous == null) {
      if (current != null) {
        restart.run();
      } else {
        messaging.sendNoPreviousTrack(player, partyMode);
      }
      return;
    }
    if (current != null) {
      pushFront.accept(current);
    }
    stopStreams.run();
    startTrack.accept(previous);
  }

  public void syncNewPartyMember(Player player, MusicParty party) {
    PlaybackSession session = sessions.get(party.getPartyId());
    if (session == null
        || (session.getState() != PlaybackState.PLAYING
            && session.getState() != PlaybackState.PAUSED)) {
      return;
    }

    Track targetTrack = party.getCurrentTrack();
    if (targetTrack == null || !plugin.network().isSupported(player)) {
      return;
    }

    long targetGeneration = session.getGeneration();

    preparationCoordinator
        .prepareTrack(targetTrack)
        .thenAccept(
            path ->
                runSync(
                    () -> {
                      if (!player.isOnline()
                          || !party.hasMember(player.getUniqueId())
                          || !targetTrack.equals(party.getCurrentTrack())
                          || !isGenerationCurrent(
                              partyGenerations, party.getPartyId(), targetGeneration)
                          || !plugin.network().isSupported(player)) {
                        return;
                      }
                      if (session.getState() != PlaybackState.PLAYING
                          && session.getState() != PlaybackState.PAUSED) {
                        return;
                      }

                      if (plugin.network().stream(player, targetTrack, path)) {
                        long positionMs = session.getPositionMs();

                        if (positionMs > 0) {
                          plugin.network().seek(player, positionMs);
                        }

                        if (session.getState() == PlaybackState.PAUSED) {
                          plugin.network().pause(player);
                        } else {
                          plugin
                              .network()
                              .sync(
                                  player,
                                  session.getSessionId(),
                                  session.getTrack().id(),
                                  SYNC_PLAYING,
                                  positionMs);
                        }

                        Set<UUID> expected = partyExpectedCompletions.get(party.getPartyId());
                        if (expected != null) {
                          expected.add(player.getUniqueId());
                        }
                        if (session.getState() == PlaybackState.PAUSED) {
                          messaging.sendPaused(player, targetTrack);
                        } else {
                          messaging.sendNowPlaying(player, targetTrack, true, false);
                        }

                        plugin.metrics().incrementTracksPlayed();
                      }
                    }));
  }

  private void startTrack(Player player, Track track) {
    startTargetTrack(player, null, track, null);
  }

  private void startPartyTrack(Player owner, MusicParty party, Track track) {
    startTargetTrack(owner, party, track, null);
  }

  private void startTargetTrack(Player actor, MusicParty party, Track track, RankedPick autoplayPick) {
    boolean partyMode = (party != null);
    UUID targetId = partyMode ? party.getPartyId() : actor.getUniqueId();
    ConcurrentMap<UUID, Long> genMap = partyMode ? partyGenerations : generations;

    predictions.remove(targetId);
    long generation = genMap.merge(targetId, 1L, Long::sum);
    preparationCoordinator.clearPreloadOwner(targetId, track.id());

    if (partyMode) {
      party.setCurrentTrack(track);
      party.setPaused(false);
      partyCompletions.put(targetId, ConcurrentHashMap.newKeySet());
      partyExpectedCompletions.put(targetId, ConcurrentHashMap.newKeySet());
    } else {
      plugin.queues().setCurrent(targetId, track);
    }

    PlaybackSession session = new PlaybackSession(targetId, track, generation);
    session.setState(PlaybackState.PREPARING);
    sessions.put(targetId, session);

    preparationCoordinator
        .prepareTrack(track)
        .thenAccept(
            path ->
                runSync(
                    () -> {
                      if (!isGenerationCurrent(genMap, targetId, generation)
                          || (!partyMode && !actor.isOnline())) {
                        return;
                      }

                      if (partyMode) {
                        Set<UUID> started = ConcurrentHashMap.newKeySet();
                        forEachSupportedOnlineMember(
                            party,
                            target -> {
                              if (plugin.network().stream(target, track, path)) {
                                plugin.metrics().incrementTracksPlayed();
                                started.add(target.getUniqueId());
                                messaging.sendNowPlaying(target, track, true, autoplayPick != null);
                                if (plugin.recommendations() != null) {
                                  plugin.recommendations().recordStart(target.getUniqueId(), track);
                                }
                              }
                            });

                        if (started.isEmpty()) {
                          party.setCurrentTrack(null);
                          partyCompletions.remove(targetId);
                          partyExpectedCompletions.remove(targetId);
                          updateSessionStateIfGenerationMatches(
                              targetId, generation, PlaybackState.FAILED);
                          messaging.sendPartyStartFailed(actor);
                          return;
                        }

                        updateSessionStateIfGenerationMatches(
                            targetId, generation, PlaybackState.PLAYING);
                        preloadNextIfConfigured(party.peekNext(), targetId);
                        partyCompletions.put(targetId, ConcurrentHashMap.newKeySet());
                        partyExpectedCompletions.put(targetId, started);
                        if (plugin.recommendations() != null) {
                          if (autoplayPick == null) plugin.recommendations().startStation(targetId, track);
                          plugin.recommendations().recordPartyStart(targetId, started, autoplayPick);
                        }
                      } else {
                        if (!plugin.network().stream(actor, track, path)) {
                          // MusicStreamer already sent the player the specific failure.
                          plugin.queues().setCurrent(targetId, null);
                          updateSessionStateIfGenerationMatches(
                              targetId, generation, PlaybackState.FAILED);
                          return;
                        }

                        plugin.metrics().incrementTracksPlayed();
                        if (plugin.recommendations() != null) {
                          plugin.recommendations().recordStart(targetId, track);
                          if (autoplayPick == null) plugin.recommendations().startStation(targetId, track);
                          plugin.recommendations().activatePick(targetId, autoplayPick);
                        }

                        updateSessionStateIfGenerationMatches(
                            targetId, generation, PlaybackState.PLAYING);
                        preloadNextIfConfigured(
                            plugin.queues().peekNext(targetId, track, true), targetId);
                        messaging.sendNowPlaying(actor, track, false, autoplayPick != null);
                      }
                    }))
        .exceptionally(
            error -> {
              plugin
                  .getLogger()
                  .warning(
                      "Could not prepare "
                          + (partyMode ? "party " : "")
                          + "track "
                          + track.title()
                          + ": "
                          + error.getMessage());

              runSync(
                  () -> {
                    if (!isGenerationCurrent(genMap, targetId, generation)) {
                      return;
                    }

                    if (partyMode) {
                      partyCompletions.remove(targetId);
                      partyExpectedCompletions.remove(targetId);
                    }
                    updateSessionStateIfGenerationMatches(
                        targetId, generation, PlaybackState.FAILED);
                    messaging.sendPrepareFailed(actor, track, partyMode);

                    if (partyMode) {
                      // Clear current before advancing so RepeatMode.ALL does not re-queue failed track.
                      party.setCurrentTrack(null);
                      Track next = party.advance(false);
                      if (next != null) {
                        Player messenger =
                            (actor != null && actor.isOnline())
                                ? actor
                                : resolveOnlinePartyMessenger(party);
                        if (messenger != null) {
                          startPartyTrack(messenger, party, next);
                        } else {
                          party.pushFront(next);
                          autoPauseOfflineParty(party, sessions.get(targetId));
                        }
                      } else {
                        party.setPaused(false);
                      }
                    } else {
                      Track next = plugin.queues().advance(targetId, null, false);
                      if (next != null) {
                        startTrack(actor, next);
                      } else {
                        plugin.queues().setCurrent(targetId, null);
                      }
                    }
                  });

              return null;
            });
  }

  public void onPartyTrackFinished(Player player, UUID streamId, Track track) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party == null
        || party.getCurrentTrack() == null
        || !party.getCurrentTrack().id().equals(track.id())) {
      return;
    }

    PlaybackSession session = sessions.get(party.getPartyId());
    if (session != null
        && session.getTrack() != null
        && session.getTrack().id().equals(track.id())
        && session.getState() == PlaybackState.COMPLETED) {
      return;
    }

    Set<UUID> completed =
        partyCompletions.computeIfAbsent(
            party.getPartyId(), ignored -> ConcurrentHashMap.newKeySet());

    completed.add(player.getUniqueId());

    Set<UUID> expected = partyExpectedCompletions.get(party.getPartyId());
    int expectedOnlineCount =
        (expected != null && !expected.isEmpty())
            ? countOnlineSupportedMembers(party, expected, true)
            : countOnlineSupportedMembers(party, party.getMembers(), false);

    if (completed.size() < Math.max(1, expectedOnlineCount)) {
      return;
    }

    Track current = party.getCurrentTrack();
    if (current == null || !current.id().equals(track.id())) {
      return;
    }

    advanceCompletedPartyTrack(party, current);
  }

  /**
   * Forces stalled party tracks to advance if all synced/started clients fail to report OP_END
   * within 30 seconds past the track's expected duration, or if all remaining online expected
   * members have already completed after other members left mid-track.
   */
  void checkPartyCompletionWatchdog() {
    if (plugin.parties() == null) {
      return;
    }
    for (MusicParty party : new ArrayList<>(plugin.parties().getAllParties())) {
      Track current = party.getCurrentTrack();
      if (current == null || party.isPaused()) {
        continue;
      }

      UUID partyId = party.getPartyId();
      PlaybackSession session = sessions.get(partyId);
      if (session == null || session.getState() != PlaybackState.PLAYING) {
        continue;
      }

      Set<UUID> completed = partyCompletions.get(partyId);
      Set<UUID> expected = partyExpectedCompletions.get(partyId);
      if (completed != null
          && !completed.isEmpty()
          && expected != null
          && !expected.isEmpty()
          && !hasPendingOnlineMember(party, expected, completed)) {
        advanceCompletedPartyTrack(party, current);
        continue;
      }

      long maxDurationMs =
          (current.durationSeconds() > 0) ? current.durationMs() + 30_000L : 900_000L;
      if (session.getPositionMs() >= maxDurationMs) {
        plugin
            .getLogger()
            .warning(
                "[VibesInDev] Party track stalled past "
                    + (current.durationSeconds() > 0
                        ? "duration + 30s"
                        : "15m unknown-duration fallback")
                    + "; force-advancing party "
                    + partyId);
        stopPartyStreams(party);
        advanceCompletedPartyTrack(party, current);
      }
    }
  }

  private void advanceCompletedPartyTrack(MusicParty party, Track track) {
    plugin.metrics().incrementTracksCompleted();

    UUID partyId = party.getPartyId();
    Set<UUID> completed = partyCompletions.remove(partyId);
    partyExpectedCompletions.remove(partyId);

    PlaybackSession session = sessions.get(partyId);
    if (session != null && session.getTrack().id().equals(track.id())) {
      session.setState(PlaybackState.COMPLETED);
    }

    if (plugin.recommendations() != null) {
      long durMs = track.durationMs();
      Set<UUID> listeners = completed == null ? new HashSet<>() : new HashSet<>(completed);
      listeners.retainAll(party.getMembers());
      plugin.recommendations().recordPartyOutcome(partyId, listeners, track, durMs, durMs,
          RecommendationManager.Outcome.COMPLETED);
    }

    Player messenger = resolveOnlinePartyMessenger(party);

    if (party.getRepeatMode() == MusicParty.RepeatMode.ONE) {
      if (messenger != null) {
        startPartyTrack(messenger, party, track);
      } else {
        autoPauseOfflineParty(party, session);
      }
      return;
    }

    party.addHistory(track);

    Track next = party.advance(true);

    if (next == null) {
      if (plugin.recommendations() != null
          && plugin.recommendations().isPartyAutoplayEnabled(partyId)) {
        if (messenger != null) {
          playNextAutoplay(messenger, party, track);
        } else {
          party.setCurrentTrack(null);
          party.setPaused(false);
        }
        return;
      }

      party.setCurrentTrack(null);
      party.setPaused(false);
      return;
    }

    if (messenger == null) {
      party.pushFront(next);
      autoPauseOfflineParty(party, session);
      return;
    }

    startPartyTrack(messenger, party, next);
  }

  private Player resolveOnlinePartyMessenger(MusicParty party) {
    if (party == null) {
      return null;
    }
    if (party.getOwner() != null) {
      Player owner = plugin.getServer().getPlayer(party.getOwner());
      if (owner != null && owner.isOnline()) {
        return owner;
      }
    }
    for (UUID member : party.getMembers()) {
      Player p = plugin.getServer().getPlayer(member);
      if (p != null && p.isOnline()) {
        return p;
      }
    }
    return null;
  }

  private void autoPauseOfflineParty(MusicParty party, PlaybackSession session) {
    party.setAutoPaused(true);
    party.setPaused(true);
    if (session != null) {
      session.setState(PlaybackState.PAUSED);
    }
  }

  private void stopPartyPlayback(MusicParty party) {
    predictions.remove(party.getPartyId());
    partyGenerations.merge(party.getPartyId(), 1L, Long::sum);

    stopPartyStreams(party);

    partyCompletions.remove(party.getPartyId());
    partyExpectedCompletions.remove(party.getPartyId());

    markStoppingAndCancelUnusedPrep(sessions.get(party.getPartyId()));

    party.clearCurrentTrack();
    party.setPaused(false);
    party.clearQueue();
    clearPreloadOwnerAndCancelUnused(party.getPartyId());
  }

  private void stopPartyStreams(MusicParty party) {
    for (UUID member : party.getMembers()) {
      Player target = plugin.getServer().getPlayer(member);
      if (target != null && target.isOnline()) {
        plugin.network().stop(target);
      }
    }
  }

  public Track current(Player player) {
    return plugin.queues().current(player.getUniqueId());
  }

  public void onPlayerQuit(UUID playerId) {
    if (playerId == null) {
      return;
    }
    predictions.remove(playerId);
    generations.merge(playerId, 1L, Long::sum);
    markStoppingAndCancelUnusedPrep(sessions.remove(playerId));
    if (plugin.queues() != null) {
      plugin.queues().clear(playerId);
    }
    clearPreloadOwnerAndCancelUnused(playerId);
  }

  public void onPartyDisband(UUID partyId) {
    if (partyId == null) {
      return;
    }
    predictions.remove(partyId);
    partyGenerations.merge(partyId, 1L, Long::sum);
    partyCompletions.remove(partyId);
    partyExpectedCompletions.remove(partyId);
    markStoppingAndCancelUnusedPrep(sessions.remove(partyId));
    clearPreloadOwnerAndCancelUnused(partyId);
  }

  private void stopCurrentOnly(Player player) {
    invalidate(player);
    plugin.network().stop(player);
  }

  private void invalidate(Player player) {
    generations.merge(player.getUniqueId(), 1L, Long::sum);
    markStoppingAndCancelUnusedPrep(sessions.get(player.getUniqueId()));
  }

  private void markStoppingAndCancelUnusedPrep(PlaybackSession session) {
    if (session != null && session.getState() != PlaybackState.COMPLETED) {
      session.setState(PlaybackState.STOPPING);
      if (session.getTrack() != null) {
        preparationCoordinator.cancelPreparationIfNotNeeded(
            session.getTrack().id(), sessions.values(), collectProtectedPreloadTrackIds());
      }
    }
  }

  private void clearPreloadOwnerAndCancelUnused(UUID ownerId) {
    List<String> affected = preparationCoordinator.clearPreloadOwner(ownerId);
    if (affected.isEmpty()) {
      return;
    }
    Set<String> protectedIds = collectProtectedPreloadTrackIds();
    for (String trackId : affected) {
      preparationCoordinator.cancelPreparationIfNotNeeded(trackId, sessions.values(), protectedIds);
    }
  }

  private Set<String> collectProtectedPreloadTrackIds() {
    Set<String> protectedIds = new HashSet<>();
    if (plugin.parties() != null) {
      for (MusicParty party : plugin.parties().getAllParties()) {
        if (party != null && party.getCurrentTrack() != null) {
          PlaybackSession partySession = sessions.get(party.getPartyId());
          if (partySession == null || isActiveState(partySession)) {
            Track next = party.peekNext();
            if (next != null && next.id() != null) {
              protectedIds.add(next.id());
            }
          }
        }
      }
    }
    if (plugin.queues() != null) {
      for (PlaybackSession session : sessions.values()) {
        if (!isActiveState(session)) {
          continue;
        }
        UUID targetId = session.getTargetId();
        Track current = plugin.queues().current(targetId);
        if (current != null) {
          Track next = plugin.queues().peekNext(targetId, current, true);
          if (next != null && next.id() != null) {
            protectedIds.add(next.id());
          }
        }
      }
    }
    return protectedIds;
  }

  private void sendQueueFullMessage(Player player, int queued, int requested, boolean party) {
    if (player == null) {
      return;
    }
    if (requested <= 1 && queued == 0) {
      player.sendMessage(
          ChatColor.YELLOW + (party ? "Party queue is full." : "Queue is full."));
    } else {
      player.sendMessage(
          ChatColor.YELLOW
              + (party ? "Party queue" : "Queue")
              + " limit reached: queued "
              + queued
              + " of "
              + requested
              + " tracks.");
    }
  }

  private void updateSessionStateIfGenerationMatches(
      UUID targetId, long generation, PlaybackState state) {
    PlaybackSession currentSession = sessions.get(targetId);
    if (currentSession != null && currentSession.getGeneration() == generation) {
      currentSession.setState(state);
    }
  }

  private boolean isGenerationCurrent(
      ConcurrentMap<UUID, Long> genMap, UUID targetId, long generation) {
    return genMap.getOrDefault(targetId, 0L) == generation;
  }

  private boolean isUrl(String input) {
    if (input == null) {
      return false;
    }
    String lower = input.toLowerCase();

    return lower.startsWith("http://")
        || lower.startsWith("https://")
        || lower.startsWith("www.")
        || lower.startsWith("spotify:");
  }

  private void sendResolveError(Player player, Throwable error) {
    Throwable cause = error;
    if (cause instanceof CompletionException && cause.getCause() != null) {
      cause = cause.getCause();
    }

    String message = cause != null ? cause.getMessage() : null;
    if (message == null || message.isBlank()) {
      message = "Unknown error.";
    }

    String finalMessage = message;
    plugin.metrics().incrementTracksFailed();
    runSync(() -> messaging.sendResolveError(player, finalMessage));
  }

  public void sendActionBarNotification(Player player, Track track) {
    messaging.sendActionBarNotification(player, track);
  }

  public void sendActionBarStatus(Player player, String message) {
    messaging.sendActionBarStatus(player, message);
  }

  public void playCustomPlaylist(Player player, String playlistName, List<Track> tracks) {
    if (tracks == null || tracks.isEmpty()) {
      messaging.sendPlaylistEmpty(player);
      return;
    }

    MusicParty party = getParty(player);
    if (party != null && !party.isOwner(player.getUniqueId())) {
      messaging.sendPartyPlaylistOwnerOnly(player);
      return;
    }
    playResolvedTracks(player, tracks, party != null, playlistName);
  }

  public void broadcastToParty(MusicParty party, String message, UUID exceptUuid) {
    messaging.broadcastParty(party, message, exceptUuid);
  }

  // =========================================================
  // RANKED AUTOPLAY RESOLUTION & SELECTION
  // =========================================================

  private void playNextAutoplay(Player player, MusicParty party, Track seed) {
    boolean partyMode = (party != null);
    if ((partyMode ? party : player) == null || seed == null) {
      return;
    }
    UUID targetId = partyMode ? party.getPartyId() : player.getUniqueId();
    long expectedGeneration =
        (partyMode ? partyGenerations : generations).getOrDefault(targetId, 0L);
    UUID seedPlayer;
    if (partyMode) {
      Player messenger = resolveOnlinePartyMessenger(party);
      seedPlayer = (messenger != null) ? messenger.getUniqueId() : party.getOwner();
    } else {
      seedPlayer = targetId;
    }

    Prediction prediction = predictions.remove(targetId);
    Set<UUID> listeners = partyMode ? Set.copyOf(party.getMembers()) : Set.of(targetId);
    boolean reuse = prediction != null && prediction.seed().equals(seed.id())
        && prediction.listeners().equals(listeners);
    CompletableFuture<List<RankedPick>> request = reuse
        ? prediction.picks() : plugin.recommendations().getOrPredictNextRanked(seedPlayer, seed);
    dispatchAutoplay(player, party, seed, seedPlayer, expectedGeneration, request, reuse);
  }

  private void dispatchAutoplay(Player player, MusicParty party, Track seed, UUID seedPlayer,
      long generation, CompletableFuture<List<RankedPick>> request, boolean reuse) {
    request.whenComplete((picks, error) -> runSync(() -> {
      if (!isAutoplayAlive(player, party, generation)) return;
      if (error != null || picks == null || picks.isEmpty()) {
        if (reuse) {
          dispatchAutoplay(player, party, seed, seedPlayer, generation,
              plugin.recommendations().getOrPredictNextRanked(seedPlayer, seed), false);
        } else {
          if (error != null) plugin.getLogger().warning("Autoplay failed: " + error.getMessage());
          clearAndNotifyAutoplayEmpty(player, party, generation);
        }
        return;
      }
      attemptAutoplayPick(player, party, picks, 0, generation);
    }));
  }

  private boolean isAutoplayAlive(Player player, MusicParty party, long expectedGeneration) {
    return (party != null)
        ? isGenerationCurrent(partyGenerations, party.getPartyId(), expectedGeneration)
            && !party.isEmpty()
        : isGenerationCurrent(generations, player.getUniqueId(), expectedGeneration);
  }

  private void clearAndNotifyAutoplayEmpty(
      Player player, MusicParty party, long expectedGeneration) {
    runSync(
        () -> {
          if (!isAutoplayAlive(player, party, expectedGeneration)) {
            return;
          }
          if (party != null) {
            party.setCurrentTrack(null);
            party.setPaused(false);
            messaging.broadcastPartyAutoplayNothingNew(party);
          } else {
            plugin.queues().setCurrent(player.getUniqueId(), null);
            messaging.sendAutoplayNothingNew(player);
          }
        });
  }

  private void attemptAutoplayPick(
      Player player,
      MusicParty party,
      List<RankedPick> picks,
      int index,
      long expectedGeneration) {
    boolean partyMode = (party != null);
    if (!isAutoplayAlive(player, party, expectedGeneration) || (!partyMode && !player.isOnline())) {
      return;
    }
    if (picks == null || index >= picks.size()) {
      clearAndNotifyAutoplayEmpty(player, party, expectedGeneration);
      return;
    }

    RankedPick pick = picks.get(index);
    Track track = (pick != null) ? pick.track() : null;
    if (track == null) {
      attemptAutoplayPick(player, party, picks, index + 1, expectedGeneration);
      return;
    }

    plugin
        .getLogger()
        .info(
            "[VibesInDev] Attempting "
                + (partyMode ? "party " : "")
                + "autoplay pick #"
                + (index + 1)
                + ": "
                + track.title()
                + " by "
                + track.artist());

    // Backup tracks were not the sampled winner. Never train on the failed winner's features.
    RankedPick playedPick = index == 0 ? pick
        : new RankedPick(track, pick.mode(), pick.source(), pick.reason(), pick.score());
    preparationCoordinator
        .prepareTrack(track)
        .thenAccept(
            path ->
                runSync(
                    () -> {
                      if (!isAutoplayAlive(player, party, expectedGeneration)) {
                        return;
                      }
                      if (partyMode) {
                        Player messenger = resolveOnlinePartyMessenger(party);
                        if (messenger != null && messenger.isOnline()) {
                          startTargetTrack(messenger, party, track, playedPick);
                        } else {
                          party.setCurrentTrack(null);
                          party.setPaused(false);
                        }
                      } else if (player.isOnline() && !plugin.network().isPlaying(player)) {
                        startTargetTrack(player, null, track, playedPick);
                      }
                    }))
        .exceptionally(
            err -> {
              plugin
                  .getLogger()
                  .warning(
                      "[VibesInDev] "
                          + (partyMode ? "Party autoplay" : "Autoplay")
                          + " pick #"
                          + (index + 1)
                          + " ("
                          + track.title()
                          + ") failed to prepare: "
                          + err.getMessage()
                          + ". Trying next pick...");
              runSync(() -> attemptAutoplayPick(player, party, picks, index + 1, expectedGeneration));
              return null;
            });
  }

  // =========================================================
  // SHARED INTERNAL HELPERS
  // =========================================================

  private MusicParty getParty(Player player) {
    return (plugin.parties() != null && player != null)
        ? plugin.parties().getPartyByPlayer(player.getUniqueId())
        : null;
  }

  private static boolean isActiveState(PlaybackSession session) {
    if (session == null) {
      return false;
    }
    PlaybackState state = session.getState();
    return state == PlaybackState.PREPARING
        || state == PlaybackState.PLAYING
        || state == PlaybackState.PAUSED;
  }

  private MusicParty requireOwnedParty(Player player) {
    MusicParty party = getParty(player);
    if (party == null) {
      messaging.sendPartyNotInParty(player);
      return null;
    }
    if (!party.isOwner(player.getUniqueId())) {
      messaging.sendPartyOwnerOnly(player);
      return null;
    }
    return party;
  }

  private boolean isOnlineSupported(Player target) {
    return target != null && target.isOnline() && plugin.network().isSupported(target);
  }

  private boolean hasPendingOnlineMember(
      MusicParty party, Set<UUID> expected, Set<UUID> completed) {
    for (UUID member : expected) {
      if (party.hasMember(member)
          && !completed.contains(member)
          && isOnlineSupported(plugin.getServer().getPlayer(member))) {
        return true;
      }
    }
    return false;
  }

  private void forEachSupportedOnlineMember(MusicParty party, Consumer<Player> action) {
    for (UUID member : party.getMembers()) {
      Player target = plugin.getServer().getPlayer(member);
      if (isOnlineSupported(target)) {
        action.accept(target);
      }
    }
  }

  private int countOnlineSupportedMembers(
      MusicParty party, Iterable<UUID> candidates, boolean checkMembership) {
    int count = 0;
    for (UUID member : candidates) {
      if (checkMembership && !party.hasMember(member)) {
        continue;
      }
      if (isOnlineSupported(plugin.getServer().getPlayer(member))) {
        count++;
      }
    }
    return count;
  }

  private static RecommendationManager.Outcome classifySkipOutcome(long playedMs, long durMs) {
    if (durMs > 0 && playedMs >= 0.8 * durMs) {
      return RecommendationManager.Outcome.COMPLETED;
    }
    if (playedMs < 30_000L || (durMs > 0 && playedMs < 0.1 * durMs)) {
      return RecommendationManager.Outcome.SKIPPED_EARLY;
    }
    return RecommendationManager.Outcome.SKIPPED_LATE;
  }

  private void runSync(Runnable task) {
    plugin.getServer().getScheduler().runTask(plugin, task);
  }
}
