package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.audio.YtDlpManager;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient;
import dev.redbeastsam.vibesindev.spotify.SpotifyHttp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@SuppressWarnings("null")
public class RecommendationEngineUpgradesTest {
  @Test
  void connectedArtistSelectionUsesStrengthAndAvoidsRecentArtists() {
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());
    profile.recordStart(new Track("old", "Old", "Recent", 180, "url"));
    Map<String, Double> relations = Map.of("Recent", 0.8, "Fresh", 0.8);
    Random random = new Random(42);
    int fresh = 0;
    for (int i = 0; i < 1000; i++) {
      if ("Fresh".equals(RecommendationEngine.chooseDiscoveryArtist("Seed", relations, profile, random))) fresh++;
    }
    assertTrue(fresh > 700 && fresh < 900);
    assertEquals("Seed", RecommendationEngine.chooseDiscoveryArtist("Seed", Map.of(), profile, random));
  }

  @Test
  void energyTransitionsIgnoreMissingOrInvalidMeasurements() {
    assertEquals(0.9, RecommendationEngine.energyTransitionMatch(0.2, 0.3), 1e-9);
    assertTrue(RecommendationEngine.energyTransitionMatch(0.2, 0.3)
        > RecommendationEngine.energyTransitionMatch(0.2, 0.9));
    assertNull(RecommendationEngine.energyTransitionMatch(null, 0.3));
    assertNull(RecommendationEngine.energyTransitionMatch(0.2, Double.NaN));
    assertNull(RecommendationEngine.energyTransitionMatch(0.2, 2.0));
  }

  @Test
  void coldStartUsesSeedGenresWhenProfileHasNoGenreHistory() {
    config.set("recommendations.context.enabled", false);
    config.set("recommendations.energy-transition-weight", 0.0);
    config.set("recommendations.cold-start-radio-weight", 0.0);
    Track seed = new Track("seed", "Seed", "Seed Artist", 180, "url");
    Track close = new Track("close", "Close", "Close Artist", 180, "url");
    Track distant = new Track("distant", "Distant", "Distant Artist", 180, "url");
    when(genreResolver.getCachedGenres("Seed Artist")).thenReturn(List.of("indie folk"));
    when(genreResolver.getCachedGenres("Close Artist")).thenReturn(List.of("indie folk"));
    when(genreResolver.getCachedGenres("Distant Artist")).thenReturn(List.of("metal"));
    var candidates = List.of(
        new RecommendationCandidate(distant, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false),
        new RecommendationCandidate(close, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false));
    var picks = engine.scoreAndRankCandidatesV2(candidates, seed,
        new PlayerTasteProfile(UUID.randomUUID()), new SessionContext(), new Random(7));
    assertFalse(picks.isEmpty());
    assertEquals("close", picks.get(0).track().id());
  }

  @Test
  void coldStartOnlyUsesRadioOrderForCurrentSeed() {
    config.set("recommendations.context.enabled", false);
    config.set("recommendations.energy-transition-weight", 0.0);
    Track seed = new Track("seed", "Seed", "Seed Artist", 180, "url");
    Track first = new Track("first", "First", "Artist A", 180, "url");
    Track second = new Track("second", "Second", "Artist B", 180, "url");
    var candidates = List.of(
        new RecommendationCandidate(first, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false, "seed", 0),
        new RecommendationCandidate(second, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false, "seed", 1));
    var picks = engine.scoreAndRankCandidatesV2(candidates, seed,
        new PlayerTasteProfile(UUID.randomUUID()), new SessionContext(), new Random(7));
    assertEquals("first", picks.get(0).track().id());
    assertTrue(picks.get(0).score() > picks.get(1).score());
    var otherSeed = new Track("other", "Other", "Seed Artist", 180, "url");
    var withoutPrior = engine.scoreAndRankCandidatesV2(candidates, otherSeed,
        new PlayerTasteProfile(UUID.randomUUID()), new SessionContext(), new Random(7));
    assertEquals(withoutPrior.get(0).score(), withoutPrior.get(1).score(), 1e-9);
  }

  private VibesInDevPlugin plugin;
  private TrackCache cache;
  private YtDlpManager ytDlp;
  private GenreResolver genreResolver;
  private YamlConfiguration config;
  private RecommendationEngine engine;

  @BeforeEach
  void setUp() {
    plugin = mock(VibesInDevPlugin.class);
    cache = mock(TrackCache.class);
    ytDlp = mock(YtDlpManager.class);
    genreResolver = mock(GenreResolver.class);
    config = new YamlConfiguration();

    config.set("recommendations.softmax-temperature", 0.0);
    config.set("recommendations.modes.familiar", 0.0);
    config.set("recommendations.modes.similar", 1.0);
    config.set("recommendations.modes.explore", 0.0);
    config.set("recommendations.context.enabled", true);
    config.set("recommendations.context.weight", 0.10);

    lenient().when(plugin.getConfig()).thenReturn(config);
    lenient().when(plugin.cache()).thenReturn(cache);
    lenient().when(plugin.ytDlp()).thenReturn(ytDlp);
    lenient().when(plugin.spotify()).thenReturn(null);
    lenient().when(cache.hasAudio(anyString())).thenReturn(false);
    lenient().when(cache.getTracksByArtist(anyString(), anyInt())).thenReturn(Collections.emptyList());
    lenient().when(cache.getArtistRelations(anyString())).thenReturn(Collections.emptyMap());
    lenient().when(cache.getLikedTracksForPlayer(any(), anyInt())).thenReturn(Collections.emptyList());
    lenient().when(cache.getPlayerSpotifyTracks(any(), anyInt())).thenReturn(Collections.emptyList());
    lenient()
        .when(cache.getTopPlayedTracksForPlayer(any(), anyInt(), anyLong()))
        .thenReturn(Collections.emptyList());
    lenient().when(genreResolver.getCachedGenres(anyString())).thenReturn(Collections.emptyList());

    engine = new RecommendationEngine(plugin, genreResolver);
  }

  @AfterEach
  void tearDown() {
    if (engine != null) {
      engine.shutdown();
    }
  }

  @Test
  @DisplayName("Spotify-free servers fall back to YouTube search for genres and related artists")
  void testYouTubeDiscoveryFallbackWithoutSpotify() throws Exception {
    Track seed = new Track("seed1", "Seed Song", "Artist Seed", 180L, "https://youtube.com/watch?v=seed1");
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());
    profile.ingestArtistGenres(List.of("synthwave"), 0.8);
    profile.registerLineage("Artist Seed", "Related Synth");

    when(ytDlp.searchTracks(contains("related synth"), anyInt()))
        .thenReturn(
            CompletableFuture.completedFuture(
                List.of(new Track("yt_rel", "Neon Drive", "Related Synth", 200L, "url_rel"))));
    when(ytDlp.searchTracks(contains("synthwave"), anyInt()))
        .thenReturn(
            CompletableFuture.completedFuture(
                List.of(new Track("yt_gen", "Midnight City", "Synth Artist", 210L, "url_gen"))));

    List<RecommendationCandidate> candidates =
        engine.fetchSpotifyCandidates(seed, profile).get(3, TimeUnit.SECONDS);

    assertTrue(
        candidates.stream().anyMatch(c -> "yt_rel".equals(c.track().id())),
        "Should surface related-artist YouTube discovery candidate");
    assertTrue(
        candidates.stream().anyMatch(c -> "yt_gen".equals(c.track().id())),
        "Should surface genre-based YouTube discovery candidate");

    // Second call within TTL should reuse cached search without re-invoking ytDlp
    engine.fetchSpotifyCandidates(seed, profile).get(3, TimeUnit.SECONDS);
    verify(ytDlp, times(1)).searchTracks(contains("synthwave"), anyInt());
  }

  @Test
  void relatedArtistDiscoveryStillRunsWhenSpotifyTopTracksAreAvailable() throws Exception {
    SpotifyClient spotify = mock(SpotifyClient.class);
    when(plugin.spotify()).thenReturn(spotify);
    when(spotify.isConfigured()).thenReturn(true);
    when(spotify.getKnownArtistId("Seed Artist")).thenReturn("artist-id");
    when(spotify.isFeatureAvailable(SpotifyHttp.Feature.ARTIST_TOP_TRACKS)).thenReturn(true);
    Track top = new Track("top", "Top Song", "Seed Artist", 200, "url");
    Track related = new Track("related", "Related Song", "Related Artist", 200, "url");
    when(spotify.getArtistTopTracks("artist-id")).thenReturn(CompletableFuture.completedFuture(List.of(top)));
    when(ytDlp.searchTracks(contains("related artist"), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(List.of(related)));
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());
    profile.registerLineage("Seed Artist", "Related Artist");
    Track seed = new Track("seed", "Seed Song", "Seed Artist", 200, "url");
    List<RecommendationCandidate> candidates = engine.fetchSpotifyCandidates(seed, profile).get(3, TimeUnit.SECONDS);
    assertTrue(candidates.stream().anyMatch(c -> c.track().id().equals("top")));
    assertTrue(candidates.stream().anyMatch(c -> c.track().id().equals("related")));
  }

  @Test
  @DisplayName("Stream A expands local catalog candidates via artist_relations")
  void testArtistRelationsExpandLocalCatalog() throws Exception {
    Track seed = new Track("seed1", "Seed Song", "Band Main", 180L, "url0");
    Track memberTrack = new Track("solo1", "Solo Hit", "Solo Member", 190L, "url1");

    when(cache.getArtistRelations("band main")).thenReturn(Map.of("solo member", 0.9));
    when(cache.getTracksByArtist("solo member", 2)).thenReturn(List.of(memberTrack));

    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());
    List<RecommendationCandidate> candidates =
        engine.fetchSpotifyCandidates(seed, profile).get(3, TimeUnit.SECONDS);

    assertTrue(
        candidates.stream()
            .anyMatch(
                c ->
                    "solo1".equals(c.track().id())
                        && c.source() == RecommendationCandidate.Source.SPOTIFY_ARTIST_TOP),
        "Related artist track from local catalog should be surfaced in Stream A");
  }

  @Test
  @DisplayName("Stream E smart pre-selection prioritizes high-affinity familiar tracks over random ones")
  void testFamiliarPreSelectionPrioritizesRelevantTracks() throws Exception {
    config.set("recommendations.candidate-pool.familiar-cap", 2);
    Track seed = new Track("seed1", "Seed Song", "Fav Artist", 180L, "url0");

    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());
    profile.ingestSpotifyArtists(List.of("Fav Artist"), null);

    List<Track> liked = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      liked.add(new Track("other_" + i, "Random Song " + i, "Random Artist " + i, 180L, "url" + i));
    }
    liked.add(new Track("fav_hit", "Favorite Track", "Fav Artist", 200L, "url_fav"));
    when(cache.getLikedTracksForPlayer(any(), anyInt())).thenReturn(liked);

    List<RecommendationCandidate> familiar =
        engine.fetchFamiliarCandidates(seed, profile).get(3, TimeUnit.SECONDS);

    assertEquals(2, familiar.size());
    assertTrue(
        familiar.stream().anyMatch(c -> "fav_hit".equals(c.track().id())),
        "Smart pre-selection should preserve high-affinity familiar track within cap");
  }

  @Test
  @DisplayName("scoreAndRankCandidatesV2 batches track_features lookup instead of N+1 queries")
  void testBatchedTrackFeaturesUsedInScoring() {
    Track seed = new Track("seed1", "Seed Song", "Artist A", 180L, "url0");
    Track chill = new Track("chill1", "Chill Song", "Artist B", 180L, "url1");
    Track intense = new Track("intense1", "Battle Song", "Artist C", 180L, "url2");

    when(cache.getTrackFeaturesBatch(anyCollection()))
        .thenReturn(
            Map.of(
                "chill1", new TrackCache.TrackFeatures(-24.0, null, null, 0.20, 0L),
                "intense1", new TrackCache.TrackFeatures(-8.0, null, null, 0.90, 0L)));

    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());
    SessionContext sessionContext = new SessionContext();
    sessionContext.setMinecraftContext(
        new MinecraftContextSampler.ContextSnapshot("NORMAL", true, false, false, true, 0.90, "combat"));

    List<RecommendationCandidate> candidates =
        List.of(
            new RecommendationCandidate(
                chill, 0.0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false),
            new RecommendationCandidate(
                intense, 0.0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false));

    List<RankedPick> picks =
        engine.scoreAndRankCandidates(
            candidates, seed, profile, sessionContext, sessionContext.getMinecraftContext());

    assertFalse(picks.isEmpty());
    assertEquals("intense1", picks.get(0).track().id());
    verify(cache, times(1)).getTrackFeaturesBatch(anyCollection());
    verify(cache, never()).getTrackFeatures(anyString());
  }

  @Test
  void measuredEnergyCanPreferSmootherTransitionWithoutGameplayContext() {
    config.set("recommendations.context.enabled", false);
    config.set("recommendations.energy-transition-weight", 0.15);
    Track seed = new Track("seed", "Seed", "Seed Artist", 180, "url");
    Track smooth = new Track("smooth", "Smooth", "Artist B", 180, "url");
    Track abrupt = new Track("abrupt", "Abrupt", "Artist C", 180, "url");
    when(cache.getTrackFeaturesBatch(anyCollection())).thenReturn(Map.of(
        "seed", new TrackCache.TrackFeatures(null, null, null, 0.2, 0L),
        "smooth", new TrackCache.TrackFeatures(null, null, null, 0.25, 0L),
        "abrupt", new TrackCache.TrackFeatures(null, null, null, 0.9, 0L)));
    List<RecommendationCandidate> candidates = List.of(
        new RecommendationCandidate(abrupt, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false),
        new RecommendationCandidate(smooth, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false));
    List<RankedPick> picks = engine.scoreAndRankCandidates(
        candidates, seed, new PlayerTasteProfile(UUID.randomUUID()), new SessionContext(), null);
    assertFalse(picks.isEmpty());
    assertEquals("smooth", picks.get(0).track().id());
  }

  @Test
  void seededRadioDoesNotMixInServerTrendOrRepeatArtistWhenOtherArtistsFit() {
    Track seed = new Track("abcdefghijk", "Song", "Singer", 210, "url");
    var songs = List.of(
        new Track("alt", "Singer - Another Song (Lyrics)", "Uploader", 220, "url"),
        new Track("b", "Bright", "B", 190, "url"),
        new Track("c", "Chill", "C", 200, "url"));
    when(ytDlp.resolveRadioMix(anyString(), anySet()))
        .thenReturn(CompletableFuture.completedFuture(songs));
    var profile = new PlayerTasteProfile(UUID.randomUUID());
    profile.recordStart(seed);
    var picks = engine.recommendNextRanked(seed, profile, new SessionContext()).join();
    assertEquals(2, picks.size());
    assertTrue(picks.stream().noneMatch(p -> p.track().id().equals("alt")));
    verify(cache, never()).getTrendingTracks(anyInt());
    verify(cache, never()).getTrackFeatures(anyString());
  }

  @Test
  void seedGenreDoesNotCreateFalseFamiliarity() {
    config.set("recommendations.mode-weights.similar.familiarity", 1.0);
    for (String name : List.of("genre", "artist", "continuity", "quality", "novelty")) {
      config.set("recommendations.mode-weights.similar." + name, 0.0);
    }
    config.set("recommendations.feature-coverage.min-features", 1);
    when(genreResolver.getCachedGenres(anyString())).thenReturn(List.of("folk"));
    Track seed = new Track("seed", "Song", "Singer", 180, "url");
    Track other = new Track("other", "Song Two", "Other", 190, "url");
    var cand = new RecommendationCandidate(other, 0, RecommendationCandidate.Source.DISCOVERY, "", false);
    var picks = engine.scoreAndRankCandidatesV2(List.of(cand), seed,
        new PlayerTasteProfile(UUID.randomUUID()), new SessionContext(), new Random(22));
    assertEquals(0.0, picks.getFirst().score(), 1e-8);
  }

  @Test
  void coListeningProvidesDiscoveryWhenArtistGraphIsEmpty() {
    Track seed = new Track("seed", "Song", "Seed Artist", 220, "url");
    Track candidate = new Track("other", "Another Song", "Neighbor", 210, "url");
    when(cache.getCoPlayedArtists("Seed Artist", 5)).thenReturn(List.of("Neighbor"));
    when(ytDlp.searchTracks("Neighbor audio", 5))
        .thenReturn(CompletableFuture.completedFuture(List.of(candidate)));
    var output = engine.fetchSpotifyCandidates(seed, new PlayerTasteProfile(UUID.randomUUID())).join();
    assertEquals(candidate, output.getFirst().track());
    verify(ytDlp, never()).searchTracks(eq("Seed Artist audio"), anyInt());
  }

  @Test
  void originalGenreCanRecoverAfterTheWholeRecentWindowDrifts() {
    var session = new SessionContext();
    var profile = new PlayerTasteProfile(UUID.randomUUID());
    var original = new Track("start", "Start", "Original", 180, "url");
    session.startStation(original);
    when(genreResolver.getCachedGenres("Original")).thenReturn(List.of("folk"));
    when(genreResolver.getCachedGenres("Fresh")).thenReturn(List.of("folk"));
    when(genreResolver.getCachedGenres("Current")).thenReturn(List.of("dance"));
    when(genreResolver.getCachedGenres("Distant")).thenReturn(List.of("dance"));
    var current = new Track("now", "Now", "Current", 180, "url");
    for (int i = 0; i < 10; i++) {
      var autoplay = new Track("auto" + i, "Song " + i, "Artist " + i, 180, "url");
      session.recordCompletedTrack(autoplay, List.of("dance"), 0, null);
      profile.recordStart(autoplay);
    }
    var candidates = List.of(
        new RecommendationCandidate(new Track("far", "Far", "Distant", 180, "url"), 0,
            RecommendationCandidate.Source.YOUTUBE_RADIO, "", false, "now", 0),
        new RecommendationCandidate(new Track("new", "New", "Fresh", 180, "url"), 0,
            RecommendationCandidate.Source.YOUTUBE_RADIO, "", false, "now", 1));
    var picks = engine.scoreAndRankCandidatesV2(candidates, current, profile, session, new Random(7));
    assertEquals("new", picks.getFirst().track().id());
    session.startStation(current);
    picks = engine.scoreAndRankCandidatesV2(candidates, current, profile, session, new Random(7));
    assertEquals("far", picks.getFirst().track().id());
  }

  @Test
  void aProviderTimeoutUsesUnplayedStationSongsBeforeTrending() throws Exception {
    var session = new SessionContext();
    var profile = new PlayerTasteProfile(UUID.randomUUID());
    var original = new Track("start", "Start", "Original", 180, "url");
    var current = new Track("now", "Now", "Current", 180, "url");
    var fresh = new Track("fresh", "Fresh", "New Artist", 180, "url");
    session.startStation(original);
    session.stationFor(original, List.of(
        new RecommendationCandidate(current, 0, RecommendationCandidate.Source.YOUTUBE_RADIO,
            "", false, "start", 0),
        new RecommendationCandidate(fresh, 0, RecommendationCandidate.Source.YOUTUBE_RADIO,
            "", false, "start", 1)));
    config.set("recommendations.stream-timeout-ms", 100);
    var picks = engine.gatherAndPickRanked(List.of(new CompletableFuture<>()), current,
        profile, session).get(3, TimeUnit.SECONDS);
    assertEquals(List.of(fresh), picks.stream().map(RankedPick::track).toList());
    verify(cache, never()).getTrendingTracks(anyInt());
  }

  @Test
  void discoveryKeepsCompetitiveNewTracksAndNeverForcesWeakOnes() {
    var candidates = new ArrayList<RecommendationCandidate>();
    var station = new java.util.HashSet<String>();
    for (int i = 0; i < 12; i++) {
      Track track = new Track("id" + i, "Song " + i, "Artist " + i, 180, "url");
      station.add(track.id());
      candidates.add(new RecommendationCandidate(track, 0.9,
          RecommendationCandidate.Source.YOUTUBE_RADIO, "", false));
    }
    for (int i = 0; i < 4; i++) {
      candidates.add(new RecommendationCandidate(
          new Track("fresh" + i, "Fresh " + i, "New Artist " + i, 180, "url"),
          0.8, RecommendationCandidate.Source.DISCOVERY, "", false));
    }
    var pool = RecommendationEngine.reserveDiscoverySlots(candidates, station, 12);
    assertEquals(12, pool.size());
    assertEquals(4, pool.stream().filter(c -> !station.contains(c.track().id())).count());
    candidates.subList(12, 16).clear();
    candidates.add(new RecommendationCandidate(
        new Track("weak", "Weak", "Weak Artist", 180, "url"), 0.1,
        RecommendationCandidate.Source.DISCOVERY, "", false));
    assertEquals(candidates, RecommendationEngine.reserveDiscoverySlots(candidates, station, 12));
  }

  @Test
  void detoursReturnThroughNewArtistsWithoutTrappingSparseSessions() {
    var session = new SessionContext();
    var first = new Track("root", "Start", "Original", 180, "url");
    var detour = new Track("detour", "Different", "Elsewhere", 180, "url");
    var off = new Track("off", "Distant", "Distant", 180, "url");
    var a = new Track("a", "First Option", "New Artist", 180, "url");
    var b = new Track("b", "Other Option", "Other Artist", 180, "url");
    session.startStation(first);
    when(genreResolver.getCachedGenres("Original")).thenReturn(List.of("folk"));
    when(genreResolver.getCachedGenres("New Artist")).thenReturn(List.of("folk"));
    when(genreResolver.getCachedGenres("Other Artist")).thenReturn(List.of("folk"));
    var candidates = List.of(off, a, b).stream().map(track -> new RecommendationCandidate(
        track, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false, detour.id(), 0))
        .toList();
    var profile = new PlayerTasteProfile(UUID.randomUUID());
    var picks = engine.scoreAndRankCandidatesV2(candidates, detour, profile, session, new Random(1));
    assertEquals(2, picks.size());
    assertTrue(picks.stream().noneMatch(p -> p.track().equals(off)));
    var sparse = engine.scoreAndRankCandidatesV2(candidates.subList(0, 2),
        detour, profile, session, new Random(1));
    assertEquals(2, sparse.size());
  }

  @Test
  void tempoAloneReordersCloseCandidatesWithOneBatchRead() {
    config.set("recommendations.context.enabled", false);
    config.set("recommendations.energy-transition-weight", 0.0);
    config.set("recommendations.tempo-transition-weight", 0.15);
    Track seed = new Track("seed", "First", "One", 180, "url");
    Track smooth = new Track("smooth", "Second", "Two", 180, "url");
    Track abrupt = new Track("abrupt", "Third", "Three", 180, "url");
    when(cache.getTrackFeaturesBatch(anyCollection())).thenReturn(Map.of(
        "seed", new TrackCache.TrackFeatures(null, null, 120.0, null, 0L),
        "smooth", new TrackCache.TrackFeatures(null, null, 122.0, null, 0L),
        "abrupt", new TrackCache.TrackFeatures(null, null, 165.0, null, 0L)));
    var candidates = List.of(
        new RecommendationCandidate(abrupt, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false),
        new RecommendationCandidate(smooth, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false));
    var picks = engine.scoreAndRankCandidatesV2(candidates, seed,
        new PlayerTasteProfile(UUID.randomUUID()), new SessionContext(), new Random(7));
    assertEquals(smooth, picks.getFirst().track());
    verify(cache).getTrackFeaturesBatch(anyCollection());
    verify(cache, never()).getTrackFeatures(anyString());
  }

  @Test
  void moodCanGuideUncachedDiscoveriesEvenWhenNoTempoOrEnergyIsAvailable() {
    config.set("recommendations.context.enabled", false);
    config.set("recommendations.energy-transition-weight", 0.0);
    config.set("recommendations.tempo-transition-weight", 0.0);
    config.set("recommendations.mood-transition-weight", 0.1);
    Track seed = new Track("seed", "First (Acoustic)", "One", 180, "url");
    Track calm = new Track("calm", "Second", "Two", 180, "url");
    Track busy = new Track("busy", "Third", "Three", 180, "url");
    when(genreResolver.getCachedGenres("Two")).thenReturn(List.of("mellow pop"));
    when(genreResolver.getCachedGenres("Three")).thenReturn(List.of("energetic pop"));
    var candidates = List.of(
        new RecommendationCandidate(busy, 0, RecommendationCandidate.Source.DISCOVERY, "", false),
        new RecommendationCandidate(calm, 0, RecommendationCandidate.Source.DISCOVERY, "", false));
    var picks = engine.scoreAndRankCandidatesV2(candidates, seed,
        new PlayerTasteProfile(UUID.randomUUID()), new SessionContext(), new Random(7));
    assertEquals(calm, picks.getFirst().track());
    assertEquals(2, picks.size());
  }

  @Test
  void earlierCompletionsGuideUnmeasuredSongsWithoutExtraQueriesOrWritingPredictions() {
    config.set("recommendations.context.enabled", false);
    Track seed = new Track("current", "Seed", "Current", 180, "url");
    Track calm = new Track("a", "Second", "Mellow", 180, "url");
    Track loud = new Track("b", "Third", "Heavy", 180, "url");
    var ctx = new SessionContext();
    for (String artist : List.of("Mellow", "Heavy", "Other", "Another")) {
      ctx.recordCompletedTrack(new Track(artist, "Earlier", artist, 180, "url"), List.of(), 0, null);
    }
    var low = new TrackCache.TrackFeatures(null, null, null, 0.35, 0);
    var high = new TrackCache.TrackFeatures(null, null, null, 0.85, 0);
    when(cache.getTrackFeaturesBatch(anyCollection())).thenAnswer(invocation -> {
      java.util.Collection<String> ids = invocation.getArgument(0);
      assertTrue(ids.containsAll(List.of("current", "Mellow", "Heavy", "a", "b")));
      return Map.of("current", low, "Mellow", low, "Heavy", high);
    });
    var candidates = List.of(
        new RecommendationCandidate(loud, 0, RecommendationCandidate.Source.DISCOVERY, "", false),
        new RecommendationCandidate(calm, 0, RecommendationCandidate.Source.DISCOVERY, "", false));
    var picks = engine.scoreAndRankCandidatesV2(candidates, seed,
        new PlayerTasteProfile(UUID.randomUUID()), ctx, new Random(7));
    assertEquals(calm, picks.getFirst().track());
    assertEquals(2, picks.size());
    verify(cache).getTrackFeaturesBatch(anyCollection());
    verify(cache, never()).getTrackFeatures(anyString());
    verify(cache, never()).saveTrackFeatures(any(), any(), any(), any(), any(), any());
  }

  @Test
  void manualStationEnergyOutlivesHistoryButResetsOnNewSelection() {
    var ctx = new SessionContext();
    var root = new Track("root", "Origin", "First", 210, "");
    var now = new Track("now", "Now", "Current", 200, "");
    ctx.startStation(root);
    for (int i = 0; i < 10; i++) {
      ctx.recordCompletedTrack(new Track("s" + i, "Song " + i, "Past", 200, ""), List.of(), 0, null);
    }
    var choices = List.of("away", "back").stream().map(id -> new RecommendationCandidate(
        new Track(id, id, id, 200, ""), 0, RecommendationCandidate.Source.DISCOVERY, "", false)).toList();
    var all = Map.of("root", new TrackCache.TrackFeatures(null, null, null, 0.40, 0),
        "now", new TrackCache.TrackFeatures(null, null, null, 0.55, 0),
        "away", new TrackCache.TrackFeatures(null, null, null, 0.61, 0),
        "back", new TrackCache.TrackFeatures(null, null, null, 0.49, 0));
    var requests = new java.util.ArrayList<List<String>>();
    when(cache.getTrackFeaturesBatch(anyCollection())).thenAnswer(call -> {
      java.util.Collection<String> ids = call.getArgument(0);
      requests.add(List.copyOf(ids));
      var subset = new java.util.HashMap<>(all);
      subset.keySet().retainAll(ids);
      return subset;
    });
    var profile = new PlayerTasteProfile(UUID.randomUUID());
    assertEquals("back", engine.scoreAndRankCandidatesV2(choices, now, profile, ctx, new Random(1))
        .getFirst().track().id());
    config.set("recommendations.station-energy-weight", 0);
    engine.scoreAndRankCandidatesV2(choices, now, profile, ctx, new Random(1));
    config.set("recommendations.station-energy-weight", 0.08);
    ctx.startStation(now);
    engine.scoreAndRankCandidatesV2(choices, now, profile, ctx, new Random(1));
    assertEquals(3, requests.size());
    assertTrue(requests.get(0).contains("root"));
    assertFalse(requests.get(1).contains("root"));
    assertFalse(requests.get(2).contains("root"));
  }

  @Test
  void differentSongsByAnUnfamiliarArtistCanConnectLinkedRadioLists() {
    var ctx = new SessionContext();
    var previous = new Track("prev", "Previous", "One", 200, "");
    var now = new Track("now", "Current", "Two", 200, "");
    var other = new Track("other", "Other", "Another", 200, "");
    var earlier = new Track("old", "Earlier", "Newcomer - Topic", 0, "");
    var fresh = new Track("fresh", "Fresh", "Newcomer", 200, "");
    ctx.startStation(new Track("first", "Origin", "First", 200, ""));
    ctx.recordCompletedTrack(previous, List.of(), 0, null);
    ctx.relatedRadio(previous, List.of(now, earlier).stream().map(t -> new RecommendationCandidate(
        t, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false, "prev", 0)).toList());
    var choices = List.of(other, fresh).stream().map(t -> new RecommendationCandidate(
        t, 0, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false, "now", 0)).toList();
    var profile = new PlayerTasteProfile(UUID.randomUUID());
    for (int i = 0; i < 6; i++) profile.recordStart(previous);
    assertEquals(fresh, engine.scoreAndRankCandidatesV2(choices, now, profile, ctx, new Random(7))
        .getFirst().track());
    when(genreResolver.getCachedGenres("Two")).thenReturn(List.of("folk"));
    when(genreResolver.getCachedGenres("Newcomer")).thenReturn(List.of("metal"));
    when(genreResolver.getCachedGenres("Another")).thenReturn(List.of("folk"));
    assertEquals(other, engine.scoreAndRankCandidatesV2(choices, now, profile, ctx, new Random(7))
        .getFirst().track());
  }
}
