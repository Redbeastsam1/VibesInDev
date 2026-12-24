package dev.redbeastsam.vibesindev.playback;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.audio.AudioFeatures;
import dev.redbeastsam.vibesindev.audio.YtDlpManager;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.metrics.MetricsManager;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.network.MusicNetworkManager;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.party.MusicPartyManager;
import dev.redbeastsam.vibesindev.queue.MusicQueueManager;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class MusicPlaybackManagerTest {
  @Mock private VibesInDevPlugin plugin;
  @Mock private Server server;
  @Mock private Player player;
  @Mock private MusicNetworkManager networkManager;
  @Mock private MusicQueueManager queueManager;
  @Mock private MetricsManager metricsManager;
  @Mock private TrackCache cache;
  @Mock private YtDlpManager ytDlp;
  @Mock private dev.redbeastsam.vibesindev.audio.FFmpegManager ffmpeg;

  private MusicPlaybackManager playbackManager;
  private final UUID playerId = UUID.randomUUID();

  @BeforeEach
  @SuppressWarnings("null")
  void setUp() {
    // Only lenient stubs or those definitely needed in setup
    lenient().when(plugin.getServer()).thenReturn(server);
    lenient().when(plugin.network()).thenReturn(networkManager);
    lenient().when(plugin.queues()).thenReturn(queueManager);
    lenient().when(plugin.metrics()).thenReturn(metricsManager);
    lenient().when(plugin.cache()).thenReturn(cache);
    lenient().when(plugin.ffmpeg()).thenReturn(ffmpeg);
    lenient().when(ffmpeg.convert(any(), any())).thenReturn(new CompletableFuture<>());
    lenient().when(player.getUniqueId()).thenReturn(playerId);
    lenient().when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));

    org.bukkit.configuration.file.FileConfiguration mockConfig =
        mock(org.bukkit.configuration.file.FileConfiguration.class);
    lenient().when(plugin.getConfig()).thenReturn(mockConfig);
    lenient().when(mockConfig.getBoolean(anyString(), anyBoolean())).thenReturn(false);
    lenient().when(mockConfig.getLong(anyString(), anyLong())).thenReturn(5000L);
    lenient().when(mockConfig.getInt(anyString(), anyInt())).thenReturn(10);

    org.bukkit.scheduler.BukkitScheduler scheduler =
        mock(org.bukkit.scheduler.BukkitScheduler.class);
    lenient().when(server.getScheduler()).thenReturn(scheduler);

    playbackManager = new MusicPlaybackManager(plugin);
  }

  @Test
  void playlistAlreadyPlayingConfirmsTheEntireBatchOnlyOnce() {
    when(player.isOnline()).thenReturn(true);
    when(networkManager.isPlaying(player)).thenReturn(true);
    var tracks = List.of(new Track("one", "First", "Artist", 180, ""),
        new Track("two", "Second", "Artist", 180, ""));
    playbackManager.playCustomPlaylist(player, "Mix", tracks);
    verify(queueManager, times(2)).enqueue(eq(playerId), any(Track.class));
    verify(player).sendMessage(contains("Queued 2 tracks"));
    verify(player, times(1)).sendMessage(anyString());
    verify(player, never()).spigot();
  }

  @Test
  void testPlay_WhenAlreadyPlaying_AddsToQueue() {
    Track track = new Track("vid2", "Another Song", "Another Artist", 200L, "");
    when(networkManager.isPlaying(player)).thenReturn(true);

    playbackManager.play(player, track);

    verify(queueManager).enqueue(playerId, track);
    verify(player).sendMessage(anyString());
  }

  @Test
  void testNext_WhenNextExists_PlaysNext() {
    Track nextTrack = new Track("vid3", "Next Song", "Next Artist", 300L, "");
    when(queueManager.advance(eq(playerId), any(), eq(false))).thenReturn(nextTrack);

    // This will attempt to prepare the next track. Let's return a dummy future so it doesn't break
    when(cache.hasAudio(anyString())).thenReturn(false);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(any(Track.class), any())).thenReturn(new CompletableFuture<>());

    playbackManager.next(player);

    verify(networkManager).stop(player);
    verify(queueManager).setCurrent(playerId, nextTrack);
  }

  @Test
  void testNext_WhenNoNext_JustStops() {
    when(queueManager.advance(eq(playerId), any(), eq(false))).thenReturn(null);

    playbackManager.next(player);

    verify(networkManager).stop(player);
    verify(queueManager).setCurrent(playerId, null);
  }

  @Test
  void testPrevious_WhenPreviousExists_PlaysPrevious() {
    Track prevTrack = new Track("vid0", "Prev Song", "Prev Artist", 150L, "");
    when(queueManager.previous(playerId)).thenReturn(prevTrack);

    when(cache.hasAudio(anyString())).thenReturn(false);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(any(Track.class), any())).thenReturn(new CompletableFuture<>());

    playbackManager.previous(player);

    verify(networkManager).stop(player);
    verify(queueManager).setCurrent(playerId, prevTrack);
  }

  @Test
  void testPlay_RapidSpam_HandledCorrectly() {
    Track track = new Track("spam", "Spam Song", "Artist", 100L, "");
    when(networkManager.isPlaying(player)).thenReturn(true);

    for (int i = 0; i < 50; i++) {
      playbackManager.play(player, track);
    }

    verify(queueManager, times(50)).enqueue(playerId, track);
    // Note: activePreparations handles deduplication when not playing.
    // For queueing, it's just a fast synchronous operation.
  }

  @Test
  void testPrepareTrack_WhenCacheCorrupted_InvalidatesCache() {
    // Arrange: cache has audio, but metadata title == artist (old regex bug)
    Track requestedTrack = new Track("spotify1", "Real Title", "Real Artist", 200L, "");
    Track corruptCached =
        new Track(
            "spotify1",
            "Real Artist",
            "Real Artist",
            200L,
            "spotify-lazy:Real Artist - Real Artist::200");

    when(cache.hasAudio("spotify1")).thenReturn(true);
    when(cache.readMetadataQuietly("spotify1")).thenReturn(corruptCached);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(any(Track.class), any())).thenReturn(new CompletableFuture<>());

    // Act: play track
    playbackManager.play(player, requestedTrack);

    // Assert: cache.invalidate was invoked for spotify1
    verify(cache).invalidate("spotify1");
  }

  @Test
  void testStartTrack_StaleCallback_IsIgnored() {
    // Arrange
    Track requestedTrack = new Track("stale", "Stale", "Artist", 100L, "");
    Track newTrack = new Track("new", "New", "Artist", 200L, "");

    // Simulating the scenario where the network callback resolves `stale`,
    // but the user has already skipped to `new`.
    lenient().when(queueManager.current(playerId)).thenReturn(newTrack);

    // Act
    // We will call the private startTrack method via a sneaky workaround, or
    // since it's private, we can't test it directly unless we trigger it.
    // Let's trigger it by calling next() and making the future complete immediately.
    lenient()
        .when(queueManager.advance(eq(playerId), any(), anyBoolean()))
        .thenReturn(requestedTrack);

    CompletableFuture<java.nio.file.Path> future = new CompletableFuture<>();
    lenient().when(cache.hasAudio(anyString())).thenReturn(false);
    lenient().when(plugin.ytDlp()).thenReturn(ytDlp);
    lenient().when(ytDlp.downloadAudio(any(Track.class), any())).thenReturn(future);

    playbackManager.next(player);

    // Now user plays newTrack, changing the current track
    lenient().when(queueManager.current(playerId)).thenReturn(newTrack);

    // Callback completes
    future.complete(null);

    // Verify networkManager.stream is NEVER called because the track is stale
    verify(networkManager, never()).stream(eq(player), eq(requestedTrack), any());
  }

  @Test
  void testPartyCompletionWatchdog_ForceAdvancesStalledTrackPastDurationPlus30s() {
    dev.redbeastsam.vibesindev.party.MusicPartyManager partyManager =
        mock(dev.redbeastsam.vibesindev.party.MusicPartyManager.class);
    when(plugin.parties()).thenReturn(partyManager);

    dev.redbeastsam.vibesindev.party.MusicParty party =
        new dev.redbeastsam.vibesindev.party.MusicParty(playerId, 100);
    Track currentTrack = new Track("t1", "Stalled Song", "Artist", 60L, "url1");
    Track nextTrack = new Track("t2", "Next Song", "Artist", 120L, "url2");
    party.enqueue(nextTrack);
    party.setCurrentTrack(currentTrack);

    when(partyManager.getAllParties()).thenReturn(java.util.List.of(party));
    when(partyManager.getPartyByPlayer(playerId)).thenReturn(party);
    when(server.getPlayer(playerId)).thenReturn(player);
    when(player.isOnline()).thenReturn(true);
    when(networkManager.isSupported(player)).thenReturn(true);
    when(cache.hasAudio(anyString())).thenReturn(false);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(any(Track.class), any())).thenReturn(new CompletableFuture<>());

    // Start current track via partyPlay so a PLAYING PlaybackSession is created on sync main thread
    java.nio.file.Path fakeAudio = java.nio.file.Path.of("t1.ogg");
    when(cache.hasAudio("t1")).thenReturn(true);
    when(cache.audio("t1")).thenReturn(fakeAudio);
    when(networkManager.stream(player, currentTrack, fakeAudio)).thenReturn(true);
    org.bukkit.scheduler.BukkitScheduler scheduler = server.getScheduler();
    doAnswer(
            inv -> {
              Runnable task = inv.getArgument(1);
              task.run();
              return null;
            })
        .when(scheduler)
        .runTask(eq(plugin), any(Runnable.class));

    party.clearCurrentTrack();
    playbackManager.playParty(player, currentTrack);
    PlaybackSession session = playbackManager.getSession(party.getPartyId());
    assertNotNull(session);
    assertEquals(PlaybackState.PLAYING, session.getState());

    // Simulate position before timeout (75s < 60s + 30s) -> should NOT advance
    session.seek(75_000L);
    playbackManager.checkPartyCompletionWatchdog();
    assertEquals(currentTrack, party.getCurrentTrack());

    // Simulate position past duration + 30s (95s >= 90s) -> should force-advance to nextTrack
    session.seek(95_000L);
    playbackManager.checkPartyCompletionWatchdog();
    assertEquals(nextTrack, party.getCurrentTrack());
  }

  @Test
  void testStop_PreservesQueueHistory() {
    Track currentTrack = new Track("t1", "Current Song", "Artist", 120L, "url1");
    when(queueManager.current(playerId)).thenReturn(currentTrack);

    playbackManager.stop(player);

    verify(queueManager).addHistory(playerId, currentTrack);
    verify(networkManager).stop(player);
    verify(queueManager).clearQueue(playerId);
    verify(queueManager).setCurrent(playerId, null);
    verify(queueManager, never()).clear(playerId);
  }

  @Test
  void testPlayInput_InParty_ConsumesRateLimitAndMetricOnce() {
    MusicPartyManager partyManager = mock(MusicPartyManager.class);
    MusicParty party = new MusicParty(playerId, 100);
    when(plugin.parties()).thenReturn(partyManager);
    when(partyManager.getPartyByPlayer(playerId)).thenReturn(party);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.search(anyString())).thenReturn(new CompletableFuture<>());

    for (int i = 0; i < 10; i++) {
      playbackManager.playInput(player, "test song");
    }

    verify(ytDlp, times(10)).search("test song");
    verify(metricsManager, times(10)).incrementTracksRequested();

    // 11th request should be rate-limited cleanly.
    playbackManager.playInput(player, "test song");
    verify(ytDlp, times(10)).search("test song");
    verify(metricsManager, times(10)).incrementTracksRequested();
  }

  @Test
  void testPartySeek_IgnoredWhilePreparing() {
    MusicPartyManager partyManager = mock(MusicPartyManager.class);
    MusicParty party = new MusicParty(playerId, 100);
    when(plugin.parties()).thenReturn(partyManager);
    when(partyManager.getPartyByPlayer(playerId)).thenReturn(party);
    when(cache.hasAudio("prep1")).thenReturn(false);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(any(Track.class), any())).thenReturn(new CompletableFuture<>());

    Track track = new Track("prep1", "Loading Song", "Artist", 120L, "url1");
    playbackManager.playParty(player, track);

    PlaybackSession session = playbackManager.getSession(party.getPartyId());
    assertNotNull(session);
    assertEquals(PlaybackState.PREPARING, session.getState());

    playbackManager.partySeek(player, 15_000L);

    verify(networkManager, never()).seek(any(), anyLong());
    verify(player).sendMessage(contains("still loading"));
  }

  @Test
  void testPlayCustomPlaylist_SoloQueueFull_HandlesGracefully() {
    when(player.isOnline()).thenReturn(true);
    when(cache.hasAudio(anyString())).thenReturn(false);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(any(Track.class), any())).thenReturn(new CompletableFuture<>());

    Track t1 = new Track("s1", "Song 1", "Artist", 100L, "u1");
    Track t2 = new Track("s2", "Song 2", "Artist", 100L, "u2");
    Track t3 = new Track("s3", "Song 3", "Artist", 100L, "u3");
    doNothing()
        .doThrow(new IllegalStateException("Queue is full"))
        .when(queueManager)
        .enqueue(eq(playerId), any(Track.class));

    assertDoesNotThrow(() -> playbackManager.playCustomPlaylist(player, "Mix", List.of(t1, t2, t3)));
    verify(queueManager, times(2)).enqueue(eq(playerId), any(Track.class));
    verify(player).sendMessage(contains("queued 1 of 2"));
    verify(player, times(1)).sendMessage(anyString());
  }

  @Test
  void testPlayCustomPlaylist_PartyQueueFull_HandlesGracefully() {
    MusicPartyManager partyManager = mock(MusicPartyManager.class);
    MusicParty party = new MusicParty(playerId, 1);
    when(plugin.parties()).thenReturn(partyManager);
    when(partyManager.getPartyByPlayer(playerId)).thenReturn(party);
    when(player.isOnline()).thenReturn(true);
    when(cache.hasAudio(anyString())).thenReturn(false);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(any(Track.class), any())).thenReturn(new CompletableFuture<>());

    Track t1 = new Track("p1", "Song 1", "Artist", 100L, "u1");
    Track t2 = new Track("p2", "Song 2", "Artist", 100L, "u2");
    Track t3 = new Track("p3", "Song 3", "Artist", 100L, "u3");

    assertDoesNotThrow(
        () -> playbackManager.playCustomPlaylist(player, "PartyMix", List.of(t1, t2, t3)));
    assertEquals(1, party.getQueueSize());
    verify(player).sendMessage(contains("queued 1 of 2"));
    verify(player, times(1)).sendMessage(anyString());
  }

  @Test
  void testPlaybackSession_FreezesOnTerminalStateAndClampsSeek() {
    Track track = new Track("t", "Title", "Artist", 100L, "u");
    PlaybackSession session = new PlaybackSession(playerId, track, 1L);

    session.seek(-5000L);
    assertEquals(0L, session.getPositionMs());

    session.setState(PlaybackState.PLAYING);
    session.seek(12_000L);
    session.setState(PlaybackState.STOPPING);
    long frozenPos = session.getPositionMs();
    assertTrue(frozenPos >= 12_000L);
  }

  @Test
  void testTrackPreparationCoordinator_CancelPropagatesAndProtectsPreload() {
    TrackPreparationCoordinator coordinator = new TrackPreparationCoordinator(plugin);
    Track track = new Track("cancel1", "Cancel", "Artist", 100L, "https://example.com/1");
    CompletableFuture<Path> downloadFuture = new CompletableFuture<>();
    when(cache.hasAudio("cancel1")).thenReturn(false);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(eq(track), any())).thenReturn(downloadFuture);

    UUID otherPlayerId = UUID.randomUUID();
    coordinator.preloadIfNeeded(track, otherPlayerId);

    PlaybackSession stoppedSession = new PlaybackSession(playerId, track, 1L);
    stoppedSession.setState(PlaybackState.STOPPING);
    coordinator.cancelPreparationIfNotNeeded("cancel1", List.of(stoppedSession));
    assertFalse(downloadFuture.isCancelled());

    coordinator.clearPreloadOwner(otherPlayerId);
    coordinator.cancelPreparationIfNotNeeded("cancel1", List.of(stoppedSession));
    assertTrue(downloadFuture.isCancelled());
  }

  @Test
  void testPartyCompletionWatchdog_UnknownDurationAdvancesAt15MinFallback() {
    MusicPartyManager partyManager = mock(MusicPartyManager.class);
    when(plugin.parties()).thenReturn(partyManager);

    MusicParty party = new MusicParty(playerId, 100);
    Track unknownTrack = new Track("u1", "Unknown Len", "Artist", 0L, "url1");
    Track nextTrack = new Track("u2", "Next Song", "Artist", 120L, "url2");
    party.enqueue(nextTrack);

    when(partyManager.getAllParties()).thenReturn(List.of(party));
    when(partyManager.getPartyByPlayer(playerId)).thenReturn(party);
    when(server.getPlayer(playerId)).thenReturn(player);
    when(player.isOnline()).thenReturn(true);
    when(networkManager.isSupported(player)).thenReturn(true);
    when(cache.hasAudio(anyString())).thenReturn(false);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(any(Track.class), any())).thenReturn(new CompletableFuture<>());

    Path fakeAudio = Path.of("u1.ogg");
    when(cache.hasAudio("u1")).thenReturn(true);
    when(cache.audio("u1")).thenReturn(fakeAudio);
    when(networkManager.stream(player, unknownTrack, fakeAudio)).thenReturn(true);
    org.bukkit.scheduler.BukkitScheduler scheduler = server.getScheduler();
    doAnswer(
            inv -> {
              Runnable task = inv.getArgument(1);
              task.run();
              return null;
            })
        .when(scheduler)
        .runTask(eq(plugin), any(Runnable.class));

    playbackManager.playParty(player, unknownTrack);
    PlaybackSession session = playbackManager.getSession(party.getPartyId());
    assertNotNull(session);

    session.seek(890_000L);
    playbackManager.checkPartyCompletionWatchdog();
    assertEquals(unknownTrack, party.getCurrentTrack());

    session.seek(900_000L);
    playbackManager.checkPartyCompletionWatchdog();
    assertEquals(nextTrack, party.getCurrentTrack());
  }

  @Test
  void testOnTrackFinished_PartyCountsCompletedOncePerTrack() {
    MusicPartyManager partyManager = mock(MusicPartyManager.class);
    when(plugin.parties()).thenReturn(partyManager);

    UUID member2Id = UUID.randomUUID();
    Player member2 = mock(Player.class);
    when(member2.getUniqueId()).thenReturn(member2Id);

    MusicParty party = new MusicParty(playerId, 100);
    party.addMember(member2Id);
    Track currentTrack = new Track("p1", "Party Song", "Artist", 120L, "url1");

    when(partyManager.getPartyByPlayer(playerId)).thenReturn(party);
    when(partyManager.getPartyByPlayer(member2Id)).thenReturn(party);
    when(server.getPlayer(playerId)).thenReturn(player);
    when(server.getPlayer(member2Id)).thenReturn(member2);
    when(player.isOnline()).thenReturn(true);
    when(member2.isOnline()).thenReturn(true);
    when(networkManager.isSupported(player)).thenReturn(true);
    when(networkManager.isSupported(member2)).thenReturn(true);

    Path fakeAudio = Path.of("p1.ogg");
    when(cache.hasAudio("p1")).thenReturn(true);
    when(cache.audio("p1")).thenReturn(fakeAudio);
    when(networkManager.stream(player, currentTrack, fakeAudio)).thenReturn(true);
    when(networkManager.stream(member2, currentTrack, fakeAudio)).thenReturn(true);
    org.bukkit.scheduler.BukkitScheduler scheduler = server.getScheduler();
    doAnswer(
            inv -> {
              Runnable task = inv.getArgument(1);
              task.run();
              return null;
            })
        .when(scheduler)
        .runTask(eq(plugin), any(Runnable.class));

    playbackManager.playParty(player, currentTrack);

    UUID streamId = UUID.randomUUID();
    playbackManager.onTrackFinished(player, streamId, currentTrack);
    verify(metricsManager, never()).incrementTracksCompleted();

    playbackManager.onTrackFinished(member2, streamId, currentTrack);
    verify(metricsManager, times(1)).incrementTracksCompleted();
  }

  @Test
  void testStartPartyTrack_FailureAdvancesToNextQueuedTrack() {
    MusicPartyManager partyManager = mock(MusicPartyManager.class);
    when(plugin.parties()).thenReturn(partyManager);

    MusicParty party = new MusicParty(playerId, 100);
    Track failTrack = new Track("f1", "Broken Song", "Artist", 100L, "url1");
    Track nextTrack = new Track("n1", "Good Song", "Artist", 100L, "url2");
    party.enqueue(nextTrack);

    when(partyManager.getPartyByPlayer(playerId)).thenReturn(party);
    when(player.isOnline()).thenReturn(true);
    when(cache.hasAudio("f1")).thenReturn(false);
    when(cache.hasAudio("n1")).thenReturn(false);
    when(plugin.ytDlp()).thenReturn(ytDlp);
    when(ytDlp.downloadAudio(eq(failTrack), any()))
        .thenReturn(CompletableFuture.failedFuture(new RuntimeException("download error")));
    when(ytDlp.downloadAudio(eq(nextTrack), any())).thenReturn(new CompletableFuture<>());
    org.bukkit.scheduler.BukkitScheduler scheduler = server.getScheduler();
    doAnswer(
            inv -> {
              Runnable task = inv.getArgument(1);
              task.run();
              return null;
            })
        .when(scheduler)
        .runTask(eq(plugin), any(Runnable.class));

    playbackManager.playParty(player, failTrack);

    assertEquals(nextTrack, party.getCurrentTrack());
  }

  @Test
  @SuppressWarnings("null")
  void testConstructor_PositionSyncTaskUsesSynchronousRunTaskTimer() {
    VibesInDevPlugin syncPlugin = mock(VibesInDevPlugin.class);
    Server syncServer = mock(Server.class);
    org.bukkit.scheduler.BukkitScheduler syncScheduler =
        mock(org.bukkit.scheduler.BukkitScheduler.class);
    org.bukkit.configuration.file.FileConfiguration syncConfig =
        mock(org.bukkit.configuration.file.FileConfiguration.class);

    when(syncPlugin.getServer()).thenReturn(syncServer);
    when(syncServer.getScheduler()).thenReturn(syncScheduler);
    when(syncPlugin.getConfig()).thenReturn(syncConfig);
    when(syncConfig.getInt("limits.requests-per-minute", 10)).thenReturn(10);
    when(syncConfig.getBoolean("playback.synchronization.enabled", true)).thenReturn(true);
    when(syncConfig.getLong("playback.synchronization.position-sync-interval-ms", 5000))
        .thenReturn(2500L);

    new MusicPlaybackManager(syncPlugin);

    verify(syncScheduler).runTaskTimer(eq(syncPlugin), any(Runnable.class), eq(50L), eq(50L));
    verify(syncScheduler, never())
        .runTaskTimerAsynchronously(eq(syncPlugin), any(Runnable.class), eq(50L), eq(50L));
    verify(syncScheduler).runTaskTimer(eq(syncPlugin), any(Runnable.class), eq(100L), eq(100L));
  }

  @Test
  @SuppressWarnings("null")
  void testCheckPreloadWatchdog_DeduplicatesAutoplayPredictionPerTrack() {
    dev.redbeastsam.vibesindev.recommendation.RecommendationManager recManager =
        mock(dev.redbeastsam.vibesindev.recommendation.RecommendationManager.class);
    Track currentTrack = new Track("t1", "Song", "Artist", 120L, "u1");

    when(plugin.recommendations()).thenReturn(recManager);
    when(plugin.getConfig().getBoolean("playback.preload-next", true)).thenReturn(true);
    doReturn(List.of(player)).when(server).getOnlinePlayers();
    when(networkManager.isPlaying(player)).thenReturn(true);
    when(networkManager.isPaused(player)).thenReturn(false);
    when(queueManager.current(playerId)).thenReturn(currentTrack);
    when(queueManager.peekNext(playerId, currentTrack, true)).thenReturn(null);
    when(recManager.isAutoplayEnabled(playerId)).thenReturn(true);
    when(recManager.getOrPredictNextRanked(playerId, currentTrack))
        .thenReturn(CompletableFuture.completedFuture(List.of()));

    playbackManager.checkPreloadWatchdog();
    playbackManager.checkPreloadWatchdog();
    playbackManager.checkPreloadWatchdog();

    verify(recManager, times(1)).getOrPredictNextRanked(playerId, currentTrack);

    // Stopping playback clears the predicted seed so a future track can predict again.
    playbackManager.stop(player);
    playbackManager.checkPreloadWatchdog();

    verify(recManager, times(2)).getOrPredictNextRanked(playerId, currentTrack);
  }

  @Test
  @SuppressWarnings("null")
  void testCheckPreloadWatchdog_AppliesPartyThresholdAndSkipsPartyPlayersInSoloLoop() {
    MusicPartyManager partyManager = mock(MusicPartyManager.class);
    dev.redbeastsam.vibesindev.recommendation.RecommendationManager recManager =
        mock(dev.redbeastsam.vibesindev.recommendation.RecommendationManager.class);
    MusicParty party = new MusicParty(playerId, 100);
    Track currentTrack = new Track("p1", "Party Song", "Artist", 200L, "u1");

    when(plugin.parties()).thenReturn(partyManager);
    when(plugin.recommendations()).thenReturn(recManager);
    when(partyManager.getAllParties()).thenReturn(List.of(party));
    when(partyManager.getPartyByPlayer(playerId)).thenReturn(party);
    when(plugin.getConfig().getBoolean("playback.preload-next", true)).thenReturn(true);
    when(plugin.getConfig().getInt("recommendations.preload-threshold-pct", 15)).thenReturn(15);
    doReturn(List.of(player)).when(server).getOnlinePlayers();
    when(server.getPlayer(playerId)).thenReturn(player);
    when(player.isOnline()).thenReturn(true);
    when(networkManager.isSupported(player)).thenReturn(true);

    Path fakeAudio = Path.of("p1.ogg");
    when(cache.hasAudio("p1")).thenReturn(true);
    when(cache.audio("p1")).thenReturn(fakeAudio);
    when(networkManager.stream(player, currentTrack, fakeAudio)).thenReturn(true);
    org.bukkit.scheduler.BukkitScheduler scheduler = server.getScheduler();
    doAnswer(
            inv -> {
              Runnable task = inv.getArgument(1);
              task.run();
              return null;
            })
        .when(scheduler)
        .runTask(eq(plugin), any(Runnable.class));

    playbackManager.playParty(player, currentTrack);
    PlaybackSession session = playbackManager.getSession(party.getPartyId());
    assertNotNull(session);

    // Early in the track (10s / 200s): party should not preload yet, and solo loop skips player.
    session.seek(10_000L);
    playbackManager.checkPreloadWatchdog();
    verify(recManager, never()).getOrPredictNextRanked(any(), any());
    verify(recManager, never()).isAutoplayEnabled(playerId);

    // Within remaining threshold (175s / 200s): party predicts once across repeated ticks.
    when(recManager.isPartyAutoplayEnabled(party.getPartyId())).thenReturn(true);
    when(recManager.getOrPredictNextRanked(playerId, currentTrack))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
    session.seek(175_000L);
    playbackManager.checkPreloadWatchdog();
    playbackManager.checkPreloadWatchdog();

    verify(recManager, times(1)).getOrPredictNextRanked(playerId, currentTrack);
    verify(recManager, never()).isAutoplayEnabled(playerId);
  }

  @Test
  void autoplayReusesPendingPreloadAfterCompletion() {
    var recs = mock(dev.redbeastsam.vibesindev.recommendation.RecommendationManager.class);
    when(plugin.recommendations()).thenReturn(recs);
    Track current = new Track("seed", "Title", "Artist", 180, "url");
    when(plugin.getConfig().getBoolean("playback.preload-next", true)).thenReturn(true);
    doReturn(List.of(player)).when(server).getOnlinePlayers();
    when(networkManager.isPlaying(player)).thenReturn(true);
    when(queueManager.current(playerId)).thenReturn(current);
    when(recs.isAutoplayEnabled(playerId)).thenReturn(true);
    when(recs.getOrPredictNextRanked(playerId, current)).thenReturn(new CompletableFuture<>());
    playbackManager.checkPreloadWatchdog();
    playbackManager.onTrackFinished(player, UUID.randomUUID(), current);
    verify(recs, times(1)).getOrPredictNextRanked(playerId, current);
  }

  @Test
  void cachedPlaybackDoesNotWaitForMissingAudioFeatures() {
    Track track = new Track("legacy", "First", "One", 180, "url");
    Path path = Path.of("legacy.ogg");
    when(cache.hasAudio(track.id())).thenReturn(true);
    when(cache.readMetadataQuietly(track.id())).thenReturn(track);
    when(cache.audio(track.id())).thenReturn(path);
    when(cache.getTrackFeatures(track.id())).thenReturn(
        new TrackCache.TrackFeatures(null, null, null, 0.45, 0L));
    var measurement = new CompletableFuture<AudioFeatures>();
    when(ffmpeg.measureFeatures(path)).thenReturn(measurement);
    var coordinator = new TrackPreparationCoordinator(plugin);
    var prepared = coordinator.prepareTrack(track);
    assertTrue(prepared.isDone());
    assertEquals(path, prepared.join());
    verify(ffmpeg, timeout(3000)).measureFeatures(path);
    assertEquals(path, coordinator.prepareTrack(track).join());
    verify(ffmpeg, times(1)).measureFeatures(path);
    measurement.complete(new AudioFeatures(-12, 6, 125.0, 0.7, 0.55));
    verify(cache, timeout(3000)).saveTrackFeatures(track.id(), -12.0, 6.0, 125.0, null, 0.55);
  }
}
