package dev.redbeastsam.vibesindev.playback;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.recommendation.RankedPick;
import dev.redbeastsam.vibesindev.recommendation.RecommendationManager;
import dev.redbeastsam.vibesindev.util.RateLimiter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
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
          .runTaskTimerAsynchronously(
              plugin,
              () -> {
                for (Player player : plugin.getServer().getOnlinePlayers()) {
                  if (player == null) {
                    continue;
                  }
                  if (plugin.network().isPlaying(player)) {
                    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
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
                              (byte) session.getState().ordinal(),
                              session.getPositionMs());
                    }
                  }
                }
              },
              intervalTicks,
              intervalTicks);
    }

    // Gapless playback + stalled party track watchdog (every 5s)
    plugin
        .getServer()
        .getScheduler()
        .runTaskTimer(
            plugin,
            () -> {
              checkPartyCompletionWatchdog();

              if (!plugin.getConfig().getBoolean("playback.preload-next", true)) {
                return;
              }

              if (plugin.parties() != null) {
                for (MusicParty party : plugin.parties().getAllParties()) {
                  if (party.getCurrentTrack() != null && !party.isPaused()) {
                    boolean autoplay =
                        plugin.recommendations() != null
                            && plugin
                                .recommendations()
                                .isPartyAutoplayEnabled(party.getPartyId());
                    preloadNextOrAutoplay(
                        party.peekNext(), autoplay, party.getOwner(), party.getCurrentTrack());
                  }
                }
              }

              for (Player player : plugin.getServer().getOnlinePlayers()) {
                if (player == null) {
                  continue;
                }
                UUID uuid = player.getUniqueId();
                if (plugin.network().isPlaying(player) && !plugin.network().isPaused(player)) {
                  Track current = plugin.queues().current(uuid);
                  if (current != null && shouldPreloadSolo(uuid, current)) {
                    boolean autoplay =
                        plugin.recommendations() != null
                            && plugin.recommendations().isAutoplayEnabled(uuid);
                    preloadNextOrAutoplay(
                        plugin.queues().peekNext(uuid, current, true), autoplay, uuid, current);
                  }
                }
              }
            },
            100L,
            100L);
  }

  public PlaybackSession getSession(UUID targetId) {
    return sessions.get(targetId);
  }

  private boolean shouldPreloadSolo(UUID uuid, Track current) {
    // Position-aware preload: only preload when within the configured remaining
    // percent of the track's duration (or last 30 seconds, whichever is larger)
    // to avoid wasting bandwidth by preloading at the very start of a long track.
    PlaybackSession session = getSession(uuid);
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
      Track next, boolean autoplayEnabled, UUID seedPlayerId, Track current) {
    if (next != null) {
      preparationCoordinator.preloadIfNeeded(next);
    } else if (autoplayEnabled && plugin.recommendations() != null) {
      plugin
          .recommendations()
          .getOrPredictNextRanked(seedPlayerId, current)
          .thenAccept(
              picks -> {
                if (picks != null && !picks.isEmpty()) {
                  preparationCoordinator.preloadIfNeeded(picks.get(0).track());
                }
              });
    }
  }

  private void preloadNextIfConfigured(Track next) {
    if (next != null && plugin.getConfig().getBoolean("playback.preload-next", true)) {
      preparationCoordinator.prepareTrack(next);
    }
  }

  public void playInput(Player player, String input) {
    if (!requestRateLimiter.tryAcquire(player.getUniqueId())) {
      messaging.sendRateLimited(player);
      return;
    }

    plugin.metrics().incrementTracksRequested();

    if (input == null || input.isBlank()) {
      messaging.sendBlankInput(player);
      return;
    }

    /*
     * If the player is in a music party, normal /music play
     * automatically controls the party.
     */
    boolean inParty =
        plugin.parties() != null && plugin.parties().getPartyByPlayer(player.getUniqueId()) != null;
    resolveAndPlayInput(player, input.trim(), inParty);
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

    if (isUrl(trimmed)) {
      messaging.sendResolving(player, trimmed, party);

      plugin
          .sources()
          .resolve(trimmed)
          .thenAccept(
              tracks ->
                  runSync(
                      () -> {
                        if (party) {
                          playResolvedPartyTracks(player, tracks);
                        } else {
                          playResolvedTracks(player, tracks);
                        }
                      }))
          .exceptionally(
              error -> {
                sendResolveError(player, error);
                return null;
              });

      return;
    }

    messaging.sendSearching(player, trimmed);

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
                      messaging.sendFoundTrack(player, track, !party);
                      if (party) {
                        playParty(player, track);
                      } else {
                        play(player, track);
                      }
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
  private void playResolvedTracks(Player player, List<Track> tracks) {
    if (!player.isOnline()) {
      return;
    }
    if (tracks == null || tracks.isEmpty()) {
      messaging.sendNoTracksFound(player, false);
      return;
    }

    play(player, tracks.get(0));

    for (int i = 1; i < tracks.size(); i++) {
      plugin.queues().enqueue(player.getUniqueId(), tracks.get(i));
    }

    if (tracks.size() > 1) {
      messaging.sendQueuedCount(player, tracks.size() - 1, false);
    }
  }

  /** Play immediately if nothing is playing. Otherwise add the track to the queue. */
  public void play(Player player, Track track) {
    if (player == null || track == null) {
      return;
    }
    UUID uuid = player.getUniqueId();

    if (plugin.network().isPlaying(player)) {
      plugin.queues().enqueue(uuid, track);
      preloadNextIfConfigured(plugin.queues().peekNext(uuid, plugin.queues().current(uuid), true));
      messaging.sendAddedToQueue(player, track, false);
      return;
    }

    startTrack(player, track, false);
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

    startTrack(player, track, false);
  }

  /** Skip the current track and play the next queued track. */
  public void next(Player player) {
    UUID uuid = player.getUniqueId();

    Track current = plugin.queues().current(uuid);

    // Record outcome signal for skipped track
    PlaybackSession curSession = getSession(uuid);
    if (current != null && plugin.recommendations() != null) {
      long playedMs = curSession != null ? curSession.getPositionMs() : 0L;
      long durMs = current.durationMs();
      RecommendationManager.Outcome outcome = classifySkipOutcome(playedMs, durMs);
      if (outcome == RecommendationManager.Outcome.SKIPPED_EARLY) {
        plugin.cache().recordTrackSkipped(uuid, current.id());
      }
      plugin.recommendations().recordOutcome(uuid, current, playedMs, durMs, outcome);
    }

    Track next = plugin.queues().advance(uuid, current, false);

    if (current != null) {
      plugin.queues().addHistory(uuid, current);
    }

    if (next == null) {
      if (plugin.recommendations() != null
          && plugin.recommendations().isAutoplayEnabled(uuid)
          && current != null) {
        stopCurrentOnly(player);
        messaging.sendAutoplayFinding(player);
        playNextAutoplayRanked(player, current);
        return;
      }

      stopCurrentOnly(player);
      plugin.queues().setCurrent(uuid, null);
      messaging.sendNoNextTrack(player, false);
      return;
    }

    stopCurrentOnly(player);

    startTrack(player, next, true);
  }

  /** Return to the previously played track. */
  public void previous(Player player) {
    UUID uuid = player.getUniqueId();

    Track current = plugin.queues().current(uuid);
    PlaybackSession session = getSession(uuid);

    if (session != null && session.getPositionMs() > 3000L && current != null) {
      seek(player, 0L);
      messaging.sendRestarted(player);
      return;
    }

    Track previous = plugin.queues().previous(uuid);

    if (previous == null) {
      if (current != null) {
        seek(player, 0L);
        messaging.sendRestarted(player);
        return;
      }
      messaging.sendNoPreviousTrack(player, false);
      return;
    }

    if (current != null) {
      plugin.queues().pushFront(uuid, current);
    }

    stopCurrentOnly(player);

    startTrack(player, previous, false);
  }

  public void pause(Player player) {
    if (!plugin.network().isPlaying(player) || plugin.network().isPaused(player)) {
      return;
    }

    plugin.network().pause(player);
    PlaybackSession session = sessions.get(player.getUniqueId());
    if (session != null) {
      session.setState(PlaybackState.PAUSED);
      messaging.sendPaused(player, session.getTrack());
    }
  }

  public void resume(Player player) {
    if (!plugin.network().isPlaying(player) || !plugin.network().isPaused(player)) {
      return;
    }

    plugin.network().resume(player);
    PlaybackSession session = sessions.get(player.getUniqueId());
    if (session != null) {
      session.setState(PlaybackState.PLAYING);
      messaging.sendResumed(player, session.getTrack());
    }
  }

  public void seek(Player player, long positionMs) {
    if (!plugin.network().isPlaying(player)) {
      return;
    }

    PlaybackSession session = sessions.get(player.getUniqueId());
    if (session != null) {
      session.seek(positionMs);
      plugin.network().seek(player, positionMs);
      messaging.sendSeeked(player, positionMs);
    }
  }

  /** Stop playback and clear the queue. */
  public void stop(Player player) {
    Track current = plugin.queues().current(player.getUniqueId());
    if (current != null) {
      plugin.queues().addHistory(player.getUniqueId(), current);
    }

    invalidate(player);
    plugin.network().stop(player);
    plugin.queues().clear(player.getUniqueId());
    messaging.sendStopped(player, false);
  }

  /** Called when the network streamer reports a natural end of a track. */
  public void onTrackFinished(Player player, UUID streamId, Track track) {
    plugin.metrics().incrementTracksCompleted();

    /*
     * Party streams are coordinated separately. Do not let a
     * party member's completion advance that player's personal queue.
     */
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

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

    plugin.queues().addHistory(uuid, track);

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
        playNextAutoplayRanked(player, track);
        return; // Don't clear current yet — wait for async recommendation
      }

      plugin.queues().setCurrent(uuid, null);
      return;
    }

    startTrack(player, next, true);
  }

  // ============================================================
  // PARTY PLAYBACK
  // ============================================================

  public void playPartyInput(Player player, String input) {
    if (!requestRateLimiter.tryAcquire(player.getUniqueId())) {
      messaging.sendRateLimited(player);
      return;
    }

    plugin.metrics().incrementTracksRequested();
    if (input == null || input.isBlank()) {
      messaging.sendBlankInput(player);
      return;
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party == null) {
      messaging.sendPartyNotInParty(player);
      return;
    }

    resolveAndPlayInput(player, input.trim(), true);
  }

  /**
   * Starts the first resolved party track and queues the rest in the shared party queue.
   *
   * <p>This is used for playlists from any supported source.
   */
  private void playResolvedPartyTracks(Player player, List<Track> tracks) {
    if (!player.isOnline()) {
      return;
    }
    if (tracks == null || tracks.isEmpty()) {
      messaging.sendNoTracksFound(player, true);
      return;
    }

    playParty(player, tracks.get(0));

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party == null) {
      return;
    }

    for (int i = 1; i < tracks.size(); i++) {
      party.enqueue(tracks.get(i));
    }

    if (tracks.size() > 1) {
      messaging.sendQueuedCount(player, tracks.size() - 1, true);
    }
  }

  public void playParty(Player player, Track track) {
    if (player == null || track == null) {
      return;
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party == null) {
      messaging.sendPartyNotInParty(player);
      return;
    }

    if (party.getCurrentTrack() != null) {
      party.enqueue(track);
      preloadNextIfConfigured(party.peekNext());
      messaging.sendAddedToQueue(player, track, true);
      return;
    }

    startPartyTrack(player, party, track);
  }

  public void partyPause(Player player) {
    MusicParty party = requireOwnedParty(player);
    if (party == null) {
      return;
    }

    if (party.getCurrentTrack() == null) {
      messaging.sendPartyNothingPlaying(player);
      return;
    }

    if (party.isPaused()) {
      messaging.sendPartyAlreadyPaused(player);
      return;
    }

    forEachSupportedOnlineMember(party, target -> plugin.network().pause(target));

    party.setPaused(true);

    PlaybackSession session = sessions.get(party.getPartyId());
    if (session != null) {
      session.setState(PlaybackState.PAUSED);
    }

    messaging.sendPartyPaused(player, party);
  }

  public void partyResume(Player player) {
    MusicParty party = requireOwnedParty(player);
    if (party == null) {
      return;
    }

    if (party.getCurrentTrack() == null) {
      messaging.sendPartyNothingPlaying(player);
      return;
    }

    if (!party.isPaused()) {
      messaging.sendPartyAlreadyPlaying(player);
      return;
    }

    forEachSupportedOnlineMember(party, target -> plugin.network().resume(target));

    party.setPaused(false);

    PlaybackSession session = sessions.get(party.getPartyId());
    if (session != null) {
      session.setState(PlaybackState.PLAYING);
    }

    messaging.sendPartyResumed(player, party);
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
    if (session != null) {
      session.seek(positionMs);
      forEachSupportedOnlineMember(party, target -> plugin.network().seek(target, positionMs));
      messaging.broadcastPartySeeked(party, player, positionMs);
    }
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
      for (UUID member : party.getMembers()) {
        plugin.recommendations().recordOutcome(member, current, playedMs, durMs, outcome);
      }
    }
    if (current != null) {
      party.addHistory(current);
    }

    Track next = party.advance(false);

    if (next == null) {
      if (plugin.recommendations() != null
          && plugin.recommendations().isPartyAutoplayEnabled(party.getPartyId())
          && current != null) {
        stopPartyStreams(party);
        messaging.broadcastPartyAutoplayFinding(party);
        playNextPartyAutoplayRanked(party, current);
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

    Track current = party.getCurrentTrack();
    PlaybackSession curSession = sessions.get(party.getPartyId());

    if (curSession != null && curSession.getPositionMs() > 3000L && current != null) {
      partySeek(player, 0L);
      messaging.broadcastPartyRestarted(party);
      return;
    }

    Track previous = party.previous();
    if (previous == null) {
      if (current != null) {
        partySeek(player, 0L);
        messaging.broadcastPartyRestarted(party);
        return;
      }
      messaging.sendNoPreviousTrack(player, true);
      return;
    }

    if (current != null) {
      party.pushFront(current);
    }

    stopPartyStreams(party);
    startPartyTrack(player, party, previous);
  }

  public void syncNewPartyMember(Player player, MusicParty party) {
    PlaybackSession session = sessions.get(party.getPartyId());
    if (session == null
        || (session.getState() != PlaybackState.PLAYING
            && session.getState() != PlaybackState.PAUSED)) {
      return;
    }

    if (party.getCurrentTrack() == null || !plugin.network().isSupported(player)) {
      return;
    }

    preparationCoordinator
        .prepareTrack(party.getCurrentTrack())
        .thenAccept(
            path ->
                runSync(
                    () -> {
                      if (plugin.network().stream(player, party.getCurrentTrack(), path)) {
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
                                  (byte) session.getState().ordinal(),
                                  positionMs);
                        }

                        Set<UUID> expected = partyExpectedCompletions.get(party.getPartyId());
                        if (expected != null) {
                          expected.add(player.getUniqueId());
                        }
                        messaging.sendActionBarNotification(player, party.getCurrentTrack());

                        plugin.metrics().incrementTracksPlayed();
                      }
                    }));
  }

  private void startPartyTrack(Player owner, MusicParty party, Track track) {
    UUID partyId = party.getPartyId();

    long generation = partyGenerations.merge(partyId, 1L, Long::sum);

    party.setCurrentTrack(track);
    party.setPaused(false);

    PlaybackSession session = new PlaybackSession(partyId, track, generation);
    session.setState(PlaybackState.PREPARING);
    sessions.put(partyId, session);

    partyCompletions.put(partyId, ConcurrentHashMap.newKeySet());
    partyExpectedCompletions.put(partyId, ConcurrentHashMap.newKeySet());

    messaging.sendPreparing(owner, track, true);

    preparationCoordinator
        .prepareTrack(track)
        .thenAccept(
            path ->
                runSync(
                    () -> {
                      if (!isPartyGenerationCurrent(partyId, generation)) {
                        return;
                      }

                      Set<UUID> started = ConcurrentHashMap.newKeySet();

                      for (UUID member : party.getMembers()) {
                        Player target = plugin.getServer().getPlayer(member);

                        if (target == null
                            || !target.isOnline()
                            || !plugin.network().isSupported(target)) {
                          continue;
                        }

                        if (plugin.network().stream(target, track, path)) {
                          plugin.metrics().incrementTracksPlayed();
                          started.add(member);
                          if (plugin.recommendations() != null) {
                            plugin.recommendations().recordStart(member, track);
                          }
                        }
                      }

                      if (started.isEmpty()) {
                        party.setCurrentTrack(null);
                        partyCompletions.remove(partyId);
                        partyExpectedCompletions.remove(partyId);
                        updateSessionStateIfGenerationMatches(
                            partyId, generation, PlaybackState.FAILED);
                        messaging.sendPlaybackStartFailed(owner, true);
                        return;
                      }

                      updateSessionStateIfGenerationMatches(
                          partyId, generation, PlaybackState.PLAYING);
                      preloadNextIfConfigured(party.peekNext());

                      partyCompletions.put(partyId, ConcurrentHashMap.newKeySet());
                      partyExpectedCompletions.put(partyId, started);

                      messaging.broadcastPartyNowPlaying(party, track);
                    }))
        .exceptionally(
            error -> {
              plugin
                  .getLogger()
                  .warning(
                      "Could not prepare party track " + track.title() + ": " + error.getMessage());

              runSync(
                  () -> {
                    if (!isPartyGenerationCurrent(partyId, generation)) {
                      return;
                    }

                    party.setCurrentTrack(null);
                    partyCompletions.remove(partyId);
                    partyExpectedCompletions.remove(partyId);
                    updateSessionStateIfGenerationMatches(
                        partyId, generation, PlaybackState.FAILED);
                    messaging.sendPrepareFailed(owner, track, true);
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
      if (completed != null && !completed.isEmpty() && expected != null && !expected.isEmpty()) {
        boolean pendingOnlineMember = false;
        for (UUID member : expected) {
          if (!party.hasMember(member) || completed.contains(member)) {
            continue;
          }
          Player target = plugin.getServer().getPlayer(member);
          if (target != null && target.isOnline() && plugin.network().isSupported(target)) {
            pendingOnlineMember = true;
            break;
          }
        }
        if (!pendingOnlineMember) {
          advanceCompletedPartyTrack(party, current);
          continue;
        }
      }

      long durMs = current.durationMs();
      if (durMs > 0 && session.getPositionMs() >= durMs + 30_000L) {
        plugin
            .getLogger()
            .warning(
                "[VibesInDev] Party track stalled past duration + 30s; force-advancing party "
                    + partyId);
        stopPartyStreams(party);
        advanceCompletedPartyTrack(party, current);
      }
    }
  }

  private void advanceCompletedPartyTrack(MusicParty party, Track track) {
    UUID partyId = party.getPartyId();
    partyCompletions.remove(partyId);
    partyExpectedCompletions.remove(partyId);

    PlaybackSession session = sessions.get(partyId);
    if (session != null && session.getTrack().id().equals(track.id())) {
      session.setState(PlaybackState.COMPLETED);
    }

    if (plugin.recommendations() != null) {
      long durMs = track.durationMs();
      for (UUID member : party.getMembers()) {
        plugin
            .recommendations()
            .recordOutcome(member, track, durMs, durMs, RecommendationManager.Outcome.COMPLETED);
      }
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
          playNextPartyAutoplayRanked(party, track);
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
    partyGenerations.merge(party.getPartyId(), 1L, Long::sum);

    stopPartyStreams(party);

    partyCompletions.remove(party.getPartyId());
    partyExpectedCompletions.remove(party.getPartyId());

    markStoppingAndCancelUnusedPrep(sessions.get(party.getPartyId()));

    party.clearCurrentTrack();
    party.setPaused(false);
    party.clearQueue();
  }

  private void stopPartyStreams(MusicParty party) {
    for (UUID member : party.getMembers()) {
      Player target = plugin.getServer().getPlayer(member);
      if (target != null && target.isOnline()) {
        plugin.network().stop(target);
      }
    }
  }

  private boolean isPartyGenerationCurrent(UUID partyId, long generation) {
    return partyGenerations.getOrDefault(partyId, 0L) == generation;
  }

  public Track current(Player player) {
    return plugin.queues().current(player.getUniqueId());
  }

  public void clear(Player player) {
    invalidate(player);
    sessions.remove(player.getUniqueId());
    plugin.queues().clear(player.getUniqueId());
  }

  public void onPlayerQuit(UUID playerId) {
    if (playerId == null) {
      return;
    }
    generations.merge(playerId, 1L, Long::sum);
    markStoppingAndCancelUnusedPrep(sessions.remove(playerId));
    if (plugin.queues() != null) {
      plugin.queues().clear(playerId);
    }
  }

  public void onPartyDisband(UUID partyId) {
    if (partyId == null) {
      return;
    }
    partyGenerations.merge(partyId, 1L, Long::sum);
    partyCompletions.remove(partyId);
    partyExpectedCompletions.remove(partyId);
    markStoppingAndCancelUnusedPrep(sessions.remove(partyId));
  }

  private void startTrack(Player player, Track track, boolean fromQueue) {
    UUID uuid = player.getUniqueId();

    long generation = generations.merge(uuid, 1L, Long::sum);

    plugin.queues().setCurrent(uuid, track);

    PlaybackSession session = new PlaybackSession(uuid, track, generation);
    session.setState(PlaybackState.PREPARING);
    sessions.put(uuid, session);

    messaging.sendPreparing(player, track, false);

    preparationCoordinator
        .prepareTrack(track)
        .thenAccept(
            path ->
                runSync(
                    () -> {
                      if (!isGenerationCurrent(uuid, generation) || !player.isOnline()) {
                        return;
                      }

                      if (!plugin.network().stream(player, track, path)) {
                        messaging.sendPlaybackStartFailed(player, false);
                        plugin.queues().setCurrent(uuid, null);
                        updateSessionStateIfGenerationMatches(
                            uuid, generation, PlaybackState.FAILED);
                        return;
                      }

                      plugin.metrics().incrementTracksPlayed();
                      if (plugin.recommendations() != null) {
                        plugin.recommendations().recordStart(uuid, track);
                      }

                      updateSessionStateIfGenerationMatches(
                          uuid, generation, PlaybackState.PLAYING);
                      preloadNextIfConfigured(plugin.queues().peekNext(uuid, track, true));
                      messaging.sendNowPlaying(player, track);
                    }))
        .exceptionally(
            error -> {
              plugin
                  .getLogger()
                  .warning("Could not prepare track " + track.title() + ": " + error.getMessage());

              runSync(
                  () -> {
                    if (!isGenerationCurrent(uuid, generation)) {
                      return;
                    }

                    messaging.sendPrepareFailed(player, track, false);
                    updateSessionStateIfGenerationMatches(
                        uuid, generation, PlaybackState.FAILED);

                    // Automatically continue with the next queued track.
                    Track next = plugin.queues().advance(uuid, null, false);
                    if (next != null) {
                      startTrack(player, next, true);
                    } else {
                      plugin.queues().setCurrent(uuid, null);
                    }
                  });

              return null;
            });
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
            session.getTrack().id(), sessions.values());
      }
    }
  }

  private void updateSessionStateIfGenerationMatches(
      UUID targetId, long generation, PlaybackState state) {
    PlaybackSession currentSession = sessions.get(targetId);
    if (currentSession != null && currentSession.getGeneration() == generation) {
      currentSession.setState(state);
    }
  }

  private boolean isGenerationCurrent(UUID player, long generation) {
    return generations.getOrDefault(player, 0L) == generation;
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

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party != null) {
      if (!party.isOwner(player.getUniqueId())) {
        messaging.sendPartyPlaylistOwnerOnly(player);
        return;
      }
      playResolvedPartyTracks(player, tracks);
      messaging.broadcastPartyPlaylistStarted(party, playlistName, tracks.size());
    } else {
      playResolvedTracks(player, tracks);
      messaging.sendPlaylistStarted(player, playlistName, tracks.size());
    }
  }

  public void broadcastToParty(MusicParty party, String message, UUID exceptUuid) {
    messaging.broadcastParty(party, message, exceptUuid);
  }

  public void broadcastToPartyAll(MusicParty party, String message) {
    messaging.broadcastParty(party, message);
  }

  // =========================================================
  // RANKED AUTOPLAY RESOLUTION & SELECTION
  // =========================================================

  private void playNextAutoplayRanked(Player player, Track seed) {
    if (player == null || seed == null) {
      return;
    }
    UUID uuid = player.getUniqueId();
    plugin
        .recommendations()
        .getOrPredictNextRanked(uuid, seed)
        .thenAccept(
            picks -> {
              if (picks == null || picks.isEmpty()) {
                clearCurrentAndNotifyAutoplayEmpty(player);
                return;
              }
              attemptAutoplayPick(player, picks, 0);
            })
        .exceptionally(
            err -> {
              plugin
                  .getLogger()
                  .warning(
                      "[VibesInDev] Autoplay recommendation failed for "
                          + player.getName()
                          + ": "
                          + err.getMessage());
              clearCurrentAndNotifyAutoplayEmpty(player);
              return null;
            });
  }

  private void clearCurrentAndNotifyAutoplayEmpty(Player player) {
    runSync(
        () -> {
          plugin.queues().setCurrent(player.getUniqueId(), null);
          messaging.sendAutoplayNothingNew(player);
        });
  }

  private void attemptAutoplayPick(Player player, List<RankedPick> picks, int index) {
    UUID uuid = player.getUniqueId();
    if (picks == null || index >= picks.size()) {
      clearCurrentAndNotifyAutoplayEmpty(player);
      return;
    }

    RankedPick pick = picks.get(index);
    Track track = pick != null ? pick.track() : null;
    if (track == null) {
      attemptAutoplayPick(player, picks, index + 1);
      return;
    }

    plugin
        .getLogger()
        .info(
            "[VibesInDev] Attempting autoplay pick #"
                + (index + 1)
                + ": "
                + track.title()
                + " by "
                + track.artist());

    preparationCoordinator
        .prepareTrack(track)
        .thenAccept(
            path ->
                runSync(
                    () -> {
                      if (player.isOnline() && !plugin.network().isPlaying(player)) {
                        if (plugin.recommendations() != null) {
                          plugin.recommendations().setLastAutoplayPick(uuid, pick);
                          plugin.recommendations().sendAutoplayNotification(player, track);
                        }
                        startTrack(player, track, true);
                      }
                    }))
        .exceptionally(
            err -> {
              plugin
                  .getLogger()
                  .warning(
                      "[VibesInDev] Autoplay pick #"
                          + (index + 1)
                          + " ("
                          + track.title()
                          + ") failed to prepare: "
                          + err.getMessage()
                          + ". Trying next pick...");
              attemptAutoplayPick(player, picks, index + 1);
              return null;
            });
  }

  private void playNextPartyAutoplayRanked(MusicParty party, Track seed) {
    if (party == null || seed == null) {
      return;
    }
    Player messenger = resolveOnlinePartyMessenger(party);
    UUID seedPlayer = (messenger != null) ? messenger.getUniqueId() : party.getOwner();
    plugin
        .recommendations()
        .getOrPredictNextRanked(seedPlayer, seed)
        .thenAccept(
            picks -> {
              if (picks == null || picks.isEmpty()) {
                clearPartyAndNotifyAutoplayEmpty(party);
                return;
              }
              attemptPartyAutoplayPick(party, picks, 0);
            })
        .exceptionally(
            err -> {
              plugin
                  .getLogger()
                  .warning(
                      "[VibesInDev] Party autoplay recommendation failed: " + err.getMessage());
              clearPartyAndNotifyAutoplayEmpty(party);
              return null;
            });
  }

  private void clearPartyAndNotifyAutoplayEmpty(MusicParty party) {
    runSync(
        () -> {
          party.setCurrentTrack(null);
          party.setPaused(false);
          messaging.broadcastPartyAutoplayNothingNew(party);
        });
  }

  private void attemptPartyAutoplayPick(MusicParty party, List<RankedPick> picks, int index) {
    if (picks == null || index >= picks.size()) {
      clearPartyAndNotifyAutoplayEmpty(party);
      return;
    }

    RankedPick pick = picks.get(index);
    Track track = pick != null ? pick.track() : null;
    if (track == null) {
      attemptPartyAutoplayPick(party, picks, index + 1);
      return;
    }

    plugin
        .getLogger()
        .info(
            "[VibesInDev] Attempting party autoplay pick #"
                + (index + 1)
                + ": "
                + track.title()
                + " by "
                + track.artist());

    preparationCoordinator
        .prepareTrack(track)
        .thenAccept(
            path ->
                runSync(
                    () -> {
                      Player messenger = resolveOnlinePartyMessenger(party);
                      if (messenger != null && messenger.isOnline()) {
                        if (plugin.recommendations() != null) {
                          plugin.recommendations().setLastAutoplayPick(party.getPartyId(), pick);
                          plugin.recommendations().setLastAutoplayPick(messenger.getUniqueId(), pick);
                        }
                        messaging.broadcastPartyAutoplayPick(party, track);
                        startPartyTrack(messenger, party, track);
                      } else {
                        party.setCurrentTrack(null);
                        party.setPaused(false);
                      }
                    }))
        .exceptionally(
            err -> {
              plugin
                  .getLogger()
                  .warning(
                      "[VibesInDev] Party autoplay pick #"
                          + (index + 1)
                          + " ("
                          + track.title()
                          + ") failed to prepare: "
                          + err.getMessage()
                          + ". Trying next pick...");
              attemptPartyAutoplayPick(party, picks, index + 1);
              return null;
            });
  }

  // =========================================================
  // SHARED INTERNAL HELPERS
  // =========================================================

  private MusicParty requireOwnedParty(Player player) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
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

  private void forEachSupportedOnlineMember(MusicParty party, Consumer<Player> action) {
    for (UUID member : party.getMembers()) {
      Player target = plugin.getServer().getPlayer(member);
      if (target != null && target.isOnline() && plugin.network().isSupported(target)) {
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
      Player target = plugin.getServer().getPlayer(member);
      if (target != null && target.isOnline() && plugin.network().isSupported(target)) {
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
