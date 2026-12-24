package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.network.MusicNetworkManager;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@SuppressWarnings("null")
public class ProfileConfigWiringTest {
  static class MutableClock extends Clock {
    private Instant currentInstant;
    private final ZoneId zoneId = ZoneId.of("UTC");

    MutableClock(Instant start) {
      this.currentInstant = start;
    }

    void advance(Duration duration) {
      this.currentInstant = this.currentInstant.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return zoneId;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return currentInstant;
    }
  }

  private Track makeTrack(String id, String title, String artist) {
    return new Track(id, title, artist, 180L, "http://example.com/audio.mp3");
  }

  @Test
  @DisplayName("RecommendationManager loads recommendations.artist-name-protect into ArtistNames")
  void testArtistNameProtectLoadedFromConfig() {
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    YamlConfiguration config = new YamlConfiguration();
    config.set(
        "recommendations.artist-name-protect",
        List.of("Protected, Comma & Ampersand", "Protected, Comma & Ampersand"));
    when(plugin.getConfig()).thenReturn(config);

    RecommendationManager manager = new RecommendationManager(plugin);
    assertNotNull(manager);

    // Must preserve the full protected artist name without splitting on ',' or '&'
    assertFalse(
        ArtistNames.sameArtist("Protected, Comma & Ampersand", "Protected"),
        "Protected artist name from config must not split on separator");
    assertTrue(
        ArtistNames.sameArtist("Protected, Comma & Ampersand", "protected, comma & ampersand"));

    Set<String> tokens = ArtistNames.tokens("Protected, Comma & Ampersand feat. Guest Star");
    assertTrue(tokens.contains("protected, comma & ampersand"));
    assertTrue(tokens.contains("guest star"));

    // Repeated calls / reloadConfig must not introduce duplicates
    manager.reloadConfig();
    long count =
        ArtistNames.getProtectedNames().stream()
            .filter(n -> n.equals("protected, comma & ampersand"))
            .count();
    assertEquals(1L, count, "Protected names set must remain deduplicated");
  }

  @Test
  @DisplayName(
      "PlayerTasteProfile applies custom signals.* gains and monopoly.window from config")
  void testSignalsAndMonopolyWindowConfigWiring() {
    YamlConfiguration config = new YamlConfiguration();
    config.set("recommendations.signals.completion-gain", 0.15);
    config.set("recommendations.signals.playlist-add-gain", 0.50);
    config.set("recommendations.signals.like-gain", 0.60);
    config.set("recommendations.signals.artist-skip-penalty", 0.30);
    config.set("recommendations.signals.dislike-artist-factor", 0.40);
    config.set("recommendations.monopoly.window", 2);

    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    when(plugin.getConfig()).thenReturn(config);

    RecommendationManager manager = new RecommendationManager(plugin);
    PlayerTasteProfile profile = manager.getOrCreateProfile(UUID.randomUUID());

    // 1. Custom playlist-add-gain = 0.50 (from baseline 0.20 -> 0.20 + 0.50 * 0.80 = 0.60)
    Track tPlay = makeTrack("tp1", "Playlist Song", "Playlist Artist");
    profile.recordPlaylistAdd(tPlay);
    assertEquals(0.60, profile.getArtistAffinity("Playlist Artist"), 0.001);

    // 2. Custom like-gain = 0.60 (from baseline 0.20 -> 0.20 + 0.60 * 0.80 = 0.68)
    Track tLike = makeTrack("tl1", "Liked Song", "Liked Artist");
    profile.recordLike(tLike);
    assertEquals(0.68, profile.getArtistAffinity("Liked Artist"), 0.001);

    // 3. Custom dislike-artist-factor = 0.40 (0.68 * (1 - 0.40) = 0.408)
    profile.recordDislike(tLike);
    assertEquals(0.408, profile.getArtistAffinity("Liked Artist"), 0.001);

    // 4. Custom monopoly.window = 2: 3rd track evicts 1st track's artist
    profile.recordStart(makeTrack("m1", "S1", "Artist One"));
    profile.recordStart(makeTrack("m2", "S2", "Artist Two"));
    assertEquals(1, profile.getRecentArtistCount("Artist One"));
    profile.recordStart(makeTrack("m3", "S3", "Artist Three"));
    assertEquals(0, profile.getRecentArtistCount("Artist One"));
    assertEquals(1, profile.getRecentArtistCount("Artist Two"));
    assertEquals(1, profile.getRecentArtistCount("Artist Three"));
  }

  @Test
  @DisplayName("isFatigued and isDisliked honor the injected Clock")
  void testIsFatiguedAndIsDislikedHonorInjectedClock() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID(), clock);

    // 1. Dislike expires after 7 days on the injected clock
    Track disliked = makeTrack("d1", "Disliked Song", "Disliked Artist");
    profile.recordDislike(disliked);
    assertTrue(profile.isDisliked("d1"));
    assertTrue(profile.isFatigued(disliked, 20, 45 * 60_000L));

    // After 6 days, still disliked and fatigued
    clock.advance(Duration.ofDays(6));
    assertTrue(profile.isDisliked("d1"));
    assertTrue(profile.isFatigued(disliked, 20, 45 * 60_000L));

    // After 7 days + 1 second, dislike expires on the injected clock
    clock.advance(Duration.ofDays(1).plusSeconds(1));
    assertFalse(profile.isDisliked("d1"));
    assertFalse(profile.isFatigued(disliked, 20, 45 * 60_000L));

    // 2. Play fatigue time-based cooldown expires on injected clock once outside track window
    Track played = makeTrack("p1", "Played Song", "Played Artist");
    profile.recordStart(played);
    // Use cooldownTracks = 0 so only the 45-minute window is tested
    assertTrue(profile.isFatigued(played, 0, 45 * 60_000L));

    clock.advance(Duration.ofMinutes(44));
    assertTrue(profile.isFatigued(played, 0, 45 * 60_000L));

    clock.advance(Duration.ofMinutes(2));
    assertFalse(profile.isFatigued(played, 0, 45 * 60_000L));
  }

  @Test
  @DisplayName(
      "RecommendationManager wires spotify-familiar enabled, saved-tracks-limit, and refresh-hours")
  void testSpotifyFamiliarConfigWiring() {
    MutableClock clock = new MutableClock(Instant.parse("2026-06-01T12:00:00Z"));
    UUID playerUuid = UUID.randomUUID();

    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    TrackCache cache = mock(TrackCache.class);
    SpotifyClient spotify = mock(SpotifyClient.class);
    YamlConfiguration config = new YamlConfiguration();
    config.set("recommendations.spotify-familiar.enabled", true);
    config.set("recommendations.spotify-familiar.saved-tracks-limit", 42);
    config.set("recommendations.spotify-familiar.refresh-hours", 12);

    when(plugin.getConfig()).thenReturn(config);
    when(plugin.cache()).thenReturn(cache);
    when(plugin.spotify()).thenReturn(spotify);
    when(spotify.hasUserAuthorization(playerUuid)).thenReturn(true);

    Track savedTrack = makeTrack("sp1", "Saved Track", "Saved Artist");
    when(spotify.fetchUserTopTracks(playerUuid, "short_term", 50))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
    when(spotify.fetchUserTopTracks(playerUuid, "medium_term", 50))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
    when(spotify.fetchUserSavedTracks(playerUuid, 42))
        .thenReturn(CompletableFuture.completedFuture(List.of(savedTrack)));
    when(spotify.fetchUserRecentlyPlayed(playerUuid, 50))
        .thenReturn(CompletableFuture.completedFuture(List.of()));

    RecommendationManager manager = new RecommendationManager(plugin, null, clock);
    assertTrue(manager.isSpotifyFamiliarEnabled());
    assertEquals(42, manager.getSpotifyFamiliarSavedTracksLimit());
    assertEquals(12, manager.getSpotifyFamiliarRefreshHours());

    // First refresh runs and passes saved-tracks-limit = 42
    manager.refreshSpotifyFamiliarIfNeeded(playerUuid).join();
    verify(spotify, times(1)).fetchUserSavedTracks(playerUuid, 42);
    verify(cache, times(1)).savePlayerSpotifyTracks(playerUuid, "saved", List.of(savedTrack));

    // Within refresh-hours (6h < 12h), does NOT re-fetch
    clock.advance(Duration.ofHours(6));
    manager.refreshSpotifyFamiliarIfNeeded(playerUuid).join();
    verify(spotify, times(1)).fetchUserSavedTracks(playerUuid, 42);

    // Past refresh-hours (another 6h -> 12h elapsed), refreshes again
    clock.advance(Duration.ofHours(6));
    manager.refreshSpotifyFamiliarIfNeeded(playerUuid).join();
    verify(spotify, times(2)).fetchUserSavedTracks(playerUuid, 42);

    // When disabled, does not fetch even after refresh-hours
    config.set("recommendations.spotify-familiar.enabled", false);
    clock.advance(Duration.ofHours(24));
    manager.refreshSpotifyFamiliarIfNeeded(playerUuid).join();
    verify(spotify, times(2)).fetchUserSavedTracks(playerUuid, 42);
  }

  @Test
  @DisplayName("onPlayerQuit saves profile and evicts tasteProfiles and autoplayStates")
  void testOnPlayerQuitEvictsCachesAfterSave() {
    UUID playerUuid = UUID.randomUUID();

    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    TrackCache cache = mock(TrackCache.class);
    MusicNetworkManager network = mock(MusicNetworkManager.class);
    YamlConfiguration config = new YamlConfiguration();

    when(plugin.getConfig()).thenReturn(config);
    when(plugin.cache()).thenReturn(cache);
    when(plugin.network()).thenReturn(network);
    when(network.getAutoplay(playerUuid)).thenReturn(true);

    RecommendationManager manager = new RecommendationManager(plugin);
    PlayerTasteProfile firstProfile = manager.getOrCreateProfile(playerUuid);
    manager.setAutoplay(playerUuid, false);
    assertFalse(manager.isAutoplayEnabled(playerUuid));

    manager.onPlayerQuit(playerUuid);

    // autoplayStates evicted immediately -> falls back to network.getAutoplay(playerUuid) == true
    assertTrue(manager.isAutoplayEnabled(playerUuid));
    // tasteProfiles evicted immediately -> getOrCreateProfile returns a fresh instance
    PlayerTasteProfile secondProfile = manager.getOrCreateProfile(playerUuid);
    assertNotSame(firstProfile, secondProfile);

    // Async quit save completes without blocking the caller thread
    manager.awaitPendingSaves(2, TimeUnit.SECONDS);
    verify(cache, times(1))
        .saveTasteProfile(
            eq(playerUuid),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyLong(),
            anyString(),
            anyString(),
            anyDouble());
  }

  @Test
  @DisplayName(
      "GenreResolver getMemoryCachedGenres is non-blocking and expired positive SQLite entries do"
          + " not ping-pong")
  void testGenreResolverMemoryCacheAndExpiredPositiveSqlite() {
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    TrackCache cache = mock(TrackCache.class);
    when(plugin.cache()).thenReturn(cache);

    long expiredTs = System.currentTimeMillis() - (31L * 24 * 3600_000L);
    when(cache.getCachedArtistGenres("daft punk"))
        .thenReturn(
            new TrackCache.CachedArtistGenres(
                List.of("french house", "electronic"), "SPOTIFY", expiredTs));

    long freshTs = System.currentTimeMillis() - 1_000L;
    when(cache.getCachedArtistGenres("kavinsky"))
        .thenReturn(
            new TrackCache.CachedArtistGenres(List.of("synthwave"), "SPOTIFY", freshTs));

    GenreResolver resolver = new GenreResolver(plugin);

    // Memory-only lookup must never touch SQLite
    assertTrue(resolver.getMemoryCachedGenres("Daft Punk").isEmpty());
    assertTrue(resolver.getMemoryCachedGenres("Kavinsky").isEmpty());
    verifyNoInteractions(cache);

    // Expired positive SQLite entry must return empty and NOT be inserted into memoryCache
    assertTrue(resolver.getCachedGenres("Daft Punk").isEmpty());
    assertTrue(resolver.getMemoryCachedGenres("Daft Punk").isEmpty());
    verify(cache, times(1)).getCachedArtistGenres("daft punk");

    // Fresh positive SQLite entry populates memoryCache for subsequent memory-only reads
    assertEquals(List.of("synthwave"), resolver.getCachedGenres("Kavinsky"));
    assertEquals(List.of("synthwave"), resolver.getMemoryCachedGenres("Kavinsky"));
    verify(cache, times(1)).getCachedArtistGenres("kavinsky");
  }

  @Test
  @DisplayName("GenreResolver and ArtistLineageEnricher shutdown close HttpClient safely")
  void testShutdownClosesHttpClientsSafely() {
    HttpClient genreClient = mock(HttpClient.class);
    doThrow(new RuntimeException("close error")).when(genreClient).close();
    GenreResolver resolver = new GenreResolver(null, genreClient, null);
    assertDoesNotThrow(resolver::shutdown);
    verify(genreClient, times(1)).close();

    HttpClient enricherClient = mock(HttpClient.class);
    doThrow(new RuntimeException("close error")).when(enricherClient).close();
    ArtistLineageEnricher enricher = new ArtistLineageEnricher(null, enricherClient, null);
    assertDoesNotThrow(enricher::shutdown);
    verify(enricherClient, times(1)).close();
  }

  @Test
  @DisplayName(
      "RecommendationManager preserves canonical profile across concurrent pre-login and"
          + " getOrCreateProfile")
  void testCanonicalProfilePreservedAcrossConcurrentHydration() throws Exception {
    UUID playerUuid = UUID.randomUUID();
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    TrackCache cache = mock(TrackCache.class);
    YamlConfiguration config = new YamlConfiguration();
    when(plugin.getConfig()).thenReturn(config);
    when(plugin.cache()).thenReturn(cache);

    CountDownLatch hydrationEntered = new CountDownLatch(1);
    CountDownLatch allowHydrationFinish = new CountDownLatch(1);

    when(cache.loadTasteProfile(playerUuid))
        .thenAnswer(
            inv -> {
              hydrationEntered.countDown();
              allowHydrationFinish.await(2, TimeUnit.SECONDS);
              return null;
            });
    when(cache.getRecentFatigueHistory(playerUuid, 50, Long.MAX_VALUE))
        .thenReturn(Collections.emptyList());
    when(cache.getTopArtistsForPlayer(playerUuid, 50)).thenReturn(Map.of("daft punk", 12));

    RecommendationManager manager = new RecommendationManager(plugin);

    AsyncPlayerPreLoginEvent preLoginEvent = mock(AsyncPlayerPreLoginEvent.class);
    when(preLoginEvent.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.ALLOWED);
    when(preLoginEvent.getUniqueId()).thenReturn(playerUuid);

    manager.onPlayerPreLogin(preLoginEvent);
    assertTrue(hydrationEntered.await(2, TimeUnit.SECONDS));

    // Concurrent main-thread access + sync disk load must share the canonical instance & hydration
    PlayerTasteProfile mainProfile = manager.getOrCreateProfile(playerUuid);
    CompletableFuture<PlayerTasteProfile> syncLoadFuture =
        CompletableFuture.supplyAsync(() -> manager.loadProfileFromDiskSync(playerUuid));

    allowHydrationFinish.countDown();

    PlayerTasteProfile diskProfile = syncLoadFuture.get(2, TimeUnit.SECONDS);
    PlayerTasteProfile asyncProfile = manager.loadProfileAsync(playerUuid).get(2, TimeUnit.SECONDS);

    assertSame(mainProfile, diskProfile);
    assertSame(mainProfile, asyncProfile);
    verify(cache, times(1)).loadTasteProfile(playerUuid);
    assertTrue(mainProfile.getArtistAffinity("daft punk") > 0.20);
    assertEquals(
        0L,
        mainProfile.getLastSyncTimestamp(),
        "Play-history bootstrap must not overwrite lastSyncTimestamp");
  }

  @Test
  @DisplayName("RecommendationManager serializes per-player SQLite saves in strict FIFO order")
  void testSerializedPerPlayerSavesAndShutdownDrain() throws Exception {
    UUID playerUuid = UUID.randomUUID();
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    TrackCache cache = mock(TrackCache.class);
    YamlConfiguration config = new YamlConfiguration();
    when(plugin.getConfig()).thenReturn(config);
    when(plugin.cache()).thenReturn(cache);

    AtomicInteger activeSaves = new AtomicInteger(0);
    AtomicInteger maxConcurrentSaves = new AtomicInteger(0);
    AtomicInteger saveCallIndex = new AtomicInteger(0);
    List<String> savedAffinitiesOrder = Collections.synchronizedList(new ArrayList<>());

    CountDownLatch firstSaveEntered = new CountDownLatch(1);
    CountDownLatch allowFirstSave = new CountDownLatch(1);
    CountDownLatch secondSaveEntered = new CountDownLatch(1);
    CountDownLatch allowSecondSave = new CountDownLatch(1);

    doAnswer(
            inv -> {
              int current = activeSaves.incrementAndGet();
              maxConcurrentSaves.accumulateAndGet(current, Math::max);
              try {
                int callNum = saveCallIndex.incrementAndGet();
                String affinitiesJson = inv.getArgument(1, String.class);
                savedAffinitiesOrder.add(affinitiesJson);
                if (callNum == 1) {
                  firstSaveEntered.countDown();
                  allowFirstSave.await(2, TimeUnit.SECONDS);
                } else if (callNum == 2) {
                  secondSaveEntered.countDown();
                  allowSecondSave.await(2, TimeUnit.SECONDS);
                }
              } finally {
                activeSaves.decrementAndGet();
              }
              return null;
            })
        .when(cache)
        .saveTasteProfile(
            eq(playerUuid),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyLong(),
            anyString(),
            anyString(),
            anyDouble());

    RecommendationManager manager = new RecommendationManager(plugin);
    PlayerTasteProfile profile = manager.getOrCreateProfile(playerUuid);

    profile.recordLike(makeTrack("t1", "Song 1", "ArtistAlpha"));
    manager.saveProfile(playerUuid);
    assertTrue(firstSaveEntered.await(2, TimeUnit.SECONDS));

    profile.recordLike(makeTrack("t2", "Song 2", "ArtistBeta"));
    manager.saveProfile(playerUuid);
    allowFirstSave.countDown();

    assertTrue(secondSaveEntered.await(2, TimeUnit.SECONDS));
    profile.recordLike(makeTrack("t3", "Song 3", "ArtistGamma"));
    manager.onPlayerQuit(playerUuid);
    allowSecondSave.countDown();

    manager.shutdown();

    assertEquals(1, maxConcurrentSaves.get(), "Per-player saves must never execute concurrently");
    assertEquals(3, savedAffinitiesOrder.size());
    assertTrue(savedAffinitiesOrder.get(0).contains("artistalpha"));
    assertFalse(savedAffinitiesOrder.get(0).contains("artistbeta"));
    assertTrue(savedAffinitiesOrder.get(1).contains("artistbeta"));
    assertFalse(savedAffinitiesOrder.get(1).contains("artistgamma"));
    assertTrue(savedAffinitiesOrder.get(2).contains("artistgamma"));
  }

  @Test
  @DisplayName("Track completion and like trigger asynchronous artist lineage enrichment once per artist")
  void testCompletionTriggersAsyncArtistLineageEnrichmentDeduplicated() throws Exception {
    UUID playerUuid = UUID.randomUUID();
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    TrackCache cache = mock(TrackCache.class);
    YamlConfiguration config = new YamlConfiguration();
    config.set("recommendations.external.lastfm-api-key", "test-key");

    when(plugin.getConfig()).thenReturn(config);
    when(plugin.cache()).thenReturn(cache);

    RecommendationManager manager = new RecommendationManager(plugin);
    CountDownLatch called = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger(0);
    manager
        .enricher()
        .setLastFmOverride(
            norm -> {
              calls.incrementAndGet();
              called.countDown();
              return CompletableFuture.completedFuture(List.of());
            });

    Track t1 = makeTrack("e1", "Track 1", "Daft Punk");
    Track t2 = makeTrack("e2", "Track 2", "daft punk");

    manager.recordOutcome(
        playerUuid, t1, 180_000L, 180_000L, RecommendationManager.Outcome.COMPLETED);
    assertTrue(called.await(2, TimeUnit.SECONDS));

    // Repeating for same normalized artist does not trigger duplicate external lookup
    manager.recordLike(playerUuid, t2);
    Thread.sleep(50L);
    assertEquals(1, calls.get());
    manager.shutdown();
  }

  @Test
  void rapidQuitPreservesLoadedTasteAndAppliesFeedbackOnce() throws Exception {
    UUID id = UUID.randomUUID();
    var plugin = mock(VibesInDevPlugin.class);
    var cache = mock(TrackCache.class);
    when(plugin.cache()).thenReturn(cache);
    when(plugin.getConfig()).thenReturn(new YamlConfiguration());
    var ready = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(cache.loadTasteProfile(id)).thenAnswer(inv -> {
      ready.countDown();
      assertTrue(release.await(5, TimeUnit.SECONDS));
      return new TrackCache.TasteProfileSnapshot(Map.of("artist", 0.8), Map.of(), Map.of(),
          Map.of(), 0L, Map.of(), Map.of(), Map.of("artist", System.currentTimeMillis()), 0.2);
    });
    var manager = new RecommendationManager(plugin);
    var profile = manager.getOrCreateProfile(id);
    assertTrue(ready.await(3, TimeUnit.SECONDS));
    manager.recordLike(id, makeTrack("t", "Title", "Artist"));
    manager.onPlayerQuit(id);
    verify(cache, never()).saveTasteProfile(any(), anyString(), anyString(), anyString(),
        anyString(), anyLong(), anyString(), anyString(), anyDouble());
    release.countDown();
    manager.shutdown();
    assertEquals(0.85, profile.getArtistAffinity("artist"), 0.001);
    verify(cache, atLeastOnce()).saveTasteProfile(eq(id), contains("artist"), anyString(),
        anyString(), anyString(), anyLong(), anyString(), anyString(), anyDouble());
  }

  @Test
  void failedLoadNeverSavesEmptyProfile() {
    UUID id = UUID.randomUUID();
    var plugin = mock(VibesInDevPlugin.class);
    var cache = mock(TrackCache.class);
    when(plugin.cache()).thenReturn(cache);
    when(plugin.getConfig()).thenReturn(new YamlConfiguration());
    when(cache.loadTasteProfile(id)).thenThrow(new IllegalStateException("read failed"));
    var manager = new RecommendationManager(plugin);
    assertThrows(java.util.concurrent.CompletionException.class, () -> manager.loadProfileAsync(id).join());
    manager.onPlayerQuit(id);
    manager.shutdown();
    verify(cache, never()).saveTasteProfile(any(), anyString(), anyString(), anyString(),
        anyString(), anyLong(), anyString(), anyString(), anyDouble());
  }

  @Test
  void predictionDoesNotStealActiveOutcomeAndPartyCountsOnlyOnce() {
    var plugin = mock(VibesInDevPlugin.class);
    var cache = mock(TrackCache.class);
    var engine = mock(RecommendationEngine.class);
    when(plugin.cache()).thenReturn(cache);
    when(plugin.getConfig()).thenReturn(new YamlConfiguration());
    UUID id = UUID.randomUUID();
    Track playing = makeTrack("one", "First", "First Artist");
    Track next = makeTrack("two", "Second", "Second Artist");
    var first = new RankedPick(playing, RecommendationMode.SIMILAR,
        RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", 0.8, "first");
    var second = new RankedPick(next, RecommendationMode.SIMILAR,
        RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", 0.8, "second");
    when(engine.recommendNextRanked(eq(playing), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(List.of(second)));
    var manager = new RecommendationManager(plugin, engine);
    manager.recordStart(id, playing);
    manager.activatePick(id, first);
    manager.getOrPredictNextRanked(id, playing).join();
    assertEquals(first, manager.getLastAutoplayPick(id));
    assertEquals(first, manager.activePick(id, playing));
    assertNull(manager.activePick(id, next));
    manager.recordOutcome(id, next, 1000, 100000, RecommendationManager.Outcome.MANUAL_STOP);
    manager.recordOutcome(id, playing, 100000, 100000, RecommendationManager.Outcome.COMPLETED);
    manager.recordOutcome(id, playing, 1000, 100000, RecommendationManager.Outcome.SKIPPED_EARLY);
    assertNull(manager.activePick(id, playing));
    verify(cache).updateRecImpressionOutcome("first", 1.0, "COMPLETED");
    verify(cache, never()).updateRecImpressionOutcome(eq("second"), anyDouble(), anyString());
    UUID party = UUID.randomUUID();
    Set<UUID> members = Set.of(id, UUID.randomUUID(), UUID.randomUUID());
    manager.recordPartyStart(party, members, second);
    assertEquals(second, manager.activePick(party, next));
    assertNull(manager.activePick(id, next));
    manager.recordPartyOutcome(party, members, next, 180000, 180000, RecommendationManager.Outcome.COMPLETED);
    verify(cache).updateRecImpressionOutcome("second", 1.0, "COMPLETED");
    assertEquals(1, manager.getOrCreateSessionContext(party).completedTrackCount());
    manager.shutdown();
  }
}
