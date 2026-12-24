package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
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
import org.mockito.ArgumentCaptor;

@SuppressWarnings("null")
public class RecommendationConfigWiringTest {
  private VibesInDevPlugin plugin;
  private TrackCache cache;
  private SpotifyClient spotify;
  private YamlConfiguration config;
  private RecommendationEngine engine;

  @BeforeEach
  void setUp() {
    plugin = mock(VibesInDevPlugin.class);
    cache = mock(TrackCache.class);
    spotify = mock(SpotifyClient.class);
    config = new YamlConfiguration();

    // Deterministic v2 baseline defaults for tests
    config.set("recommendations.softmax-temperature", 0.0);
    config.set("recommendations.modes.familiar", 0.0);
    config.set("recommendations.modes.similar", 1.0);
    config.set("recommendations.modes.explore", 0.0);

    lenient().when(plugin.getConfig()).thenReturn(config);
    lenient().when(plugin.cache()).thenReturn(cache);
    lenient().when(plugin.spotify()).thenReturn(spotify);
    lenient().when(cache.getLikedTracksForPlayer(any(), anyInt())).thenReturn(Collections.emptyList());
    lenient()
        .when(cache.getPlayerSpotifyTracks(any(), anyInt()))
        .thenReturn(Collections.emptyList());
    lenient()
        .when(cache.getTopPlayedTracksForPlayer(any(), anyInt(), anyLong()))
        .thenReturn(Collections.emptyList());
  }

  @AfterEach
  void tearDown() {
    if (engine != null) {
      engine.shutdown();
    }
  }

  private Track makeTrack(String id, String title, String artist) {
    return new Track(id, title, artist, 180L, "https://example.com/" + id);
  }

  @Test
  @DisplayName(
      "feature-coverage.min-weight-coverage is honored and falls back to legacy"
          + " min-feature-coverage")
  void testMinWeightCoverageAndLegacyFallback() {
    // Only quality weight (0.30) is available when hasGenre == false -> coverage = 0.30
    config.set("recommendations.mode-weights.similar.genre", 0.70);
    config.set("recommendations.mode-weights.similar.artist", 0.00);
    config.set("recommendations.mode-weights.similar.continuity", 0.00);
    config.set("recommendations.mode-weights.similar.familiarity", 0.00);
    config.set("recommendations.mode-weights.similar.quality", 0.30);
    config.set("recommendations.mode-weights.similar.novelty", 0.00);
    config.set("recommendations.feature-coverage.min-features", 1);

    Track seed = makeTrack("seed", "Seed", "Artist Seed");
    Track cand = makeTrack("c1", "Candidate One", "Artist One");
    List<RecommendationCandidate> candidates =
        List.of(
            new RecommendationCandidate(
                cand, 0.0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false));

    // 1. Primary path passes when coverage 0.30 >= 0.25
    config.set("recommendations.feature-coverage.min-weight-coverage", 0.25);
    engine = new RecommendationEngine(plugin);
    List<RankedPick> passPicks =
        engine.scoreAndRankCandidatesV2(candidates, seed, new PlayerTasteProfile(UUID.randomUUID()), new Random(1));
    assertEquals(1, passPicks.size(), "0.30 coverage must pass 0.25 threshold");
    engine.shutdown();

    // 2. Primary path rejects when coverage 0.30 < 0.50 (even if legacy key is lower)
    config.set("recommendations.feature-coverage.min-weight-coverage", 0.50);
    config.set("recommendations.min-feature-coverage", 0.10);
    engine = new RecommendationEngine(plugin);
    List<RankedPick> rejectPicks =
        engine.scoreAndRankCandidatesV2(candidates, seed, new PlayerTasteProfile(UUID.randomUUID()), new Random(1));
    assertTrue(rejectPicks.isEmpty(), "Primary path 0.50 must take precedence and reject 0.30");
    engine.shutdown();

    // 3. Fallback to legacy min-feature-coverage when primary path is unset
    config.set("recommendations.feature-coverage.min-weight-coverage", null);
    config.set("recommendations.min-feature-coverage", 0.50);
    engine = new RecommendationEngine(plugin);
    List<RankedPick> fallbackRejectPicks =
        engine.scoreAndRankCandidatesV2(candidates, seed, new PlayerTasteProfile(UUID.randomUUID()), new Random(1));
    assertTrue(fallbackRejectPicks.isEmpty(), "Legacy fallback key 0.50 must reject 0.30");
  }

  @Test
  @DisplayName(
      "candidate-pool.per-genre-limit is honored and falls back to legacy per-genre-limit")
  void testPerGenreLimitAndLegacyFallback() {
    when(spotify.isConfigured()).thenReturn(true);
    when(spotify.isFeatureAvailable(SpotifyHttp.Feature.GENRE_SEARCH)).thenReturn(true);
    when(spotify.searchGenreTracks(anyString(), anyInt()))
        .thenReturn(CompletableFuture.completedFuture(Collections.emptyList()));

    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());
    profile.restoreFromSnapshot(
        null, null, Map.of("synthwave", 1.0), null, null, null, System.currentTimeMillis(), null);
    Track seed = makeTrack("seed", "Seed", "Artist Seed");

    // 1. Primary path
    config.set("recommendations.candidate-pool.per-genre-limit", 7);
    engine = new RecommendationEngine(plugin);
    engine.fetchSpotifyCandidates(seed, profile).join();
    verify(spotify).searchGenreTracks("synthwave", 7);
    engine.shutdown();

    // 2. Fallback to legacy path when primary unset
    config.set("recommendations.candidate-pool.per-genre-limit", null);
    config.set("recommendations.per-genre-limit", 5);
    engine = new RecommendationEngine(plugin);
    engine.fetchSpotifyCandidates(seed, profile).join();
    verify(spotify).searchGenreTracks("synthwave", 5);
  }

  @Test
  @DisplayName("candidate-pool.max-total caps combined candidate pool cleanly")
  void testCandidatePoolMaxTotalCap() {
    config.set("recommendations.candidate-pool.max-total", 3);
    config.set("recommendations.telemetry.enabled", true);

    engine = new RecommendationEngine(plugin);
    Track seed = makeTrack("seed", "Seed", "Artist Seed");
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());

    List<RecommendationCandidate> candidates = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      Track t = makeTrack("t_" + i, "Track " + i, "Artist " + i);
      candidates.add(
          new RecommendationCandidate(
              t, 0.0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", i >= 5));
    }

    List<RankedPick> picks =
        engine.scoreAndRankCandidatesV2(candidates, seed, profile, new Random(1));
    assertEquals(3, picks.size());
    for (RankedPick pick : picks) {
      int idx = Integer.parseInt(pick.track().id().substring(2));
      assertTrue(idx < 3, "Candidates beyond max-total=3 must not enter scoring pool");
    }

    ArgumentCaptor<Integer> rawCapCaptor = ArgumentCaptor.forClass(Integer.class);
    verify(cache)
        .logRecImpression(
            anyString(),
            anyLong(),
            any(),
            any(),
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyDouble(),
            anyString(),
            anyInt(),
            rawCapCaptor.capture(),
            anyInt(),
            anyString(),
            anyString(),
            anyLong(),
            anyString(),
            anyList());
    assertEquals(3, rawCapCaptor.getValue());
  }

  @Test
  @DisplayName("softmax-top-k limits MMR shortlist size passed to CandidateSelector")
  void testSoftmaxTopKHonored() {
    config.set("recommendations.softmax-top-k", 2);
    engine = new RecommendationEngine(plugin);

    Track seed = makeTrack("seed", "Seed", "Artist Seed");
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());

    List<RecommendationCandidate> candidates = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      candidates.add(
          new RecommendationCandidate(
              makeTrack("t_" + i, "Song " + i, "Artist " + i),
              0.0,
              RecommendationCandidate.Source.YOUTUBE_RADIO,
              "Radio",
              false));
    }

    List<RankedPick> picks =
        engine.scoreAndRankCandidatesV2(candidates, seed, profile, new Random(1));
    assertEquals(2, picks.size(), "softmax-top-k=2 must limit MMR list to 2 candidates");
  }

  @Test
  @DisplayName("relaxation.enabled=false runs only Level 0 and blocks L2-only candidates")
  void testRelaxationDisabledRunsOnlyLevel0() {
    Track seed = makeTrack("seed", "Seed", "Artist Seed");
    Track fatiguedL2 = makeTrack("t1", "Song One", "Artist One");
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());

    // Played 12 tracks ago and 25 minutes ago: blocked at L0 (20/45m) & L1 (20/22.5m), eligible at
    // L2 (10/15m)
    long now = System.currentTimeMillis();
    long twentyFiveMinsAgo = now - (25 * 60_000L);
    List<PlayerTasteProfile.FatigueEntry> fatigueList = new ArrayList<>();
    fatigueList.add(
        new PlayerTasteProfile.FatigueEntry(
            fatiguedL2.id(), fatiguedL2.artist(), fatiguedL2.title(), twentyFiveMinsAgo));
    for (int i = 0; i < 12; i++) {
      fatigueList.add(
          new PlayerTasteProfile.FatigueEntry("dummy_" + i, "Dummy " + i, "Dummy Title " + i, now));
    }
    profile.restoreFatigue(fatigueList);

    List<RecommendationCandidate> candidates =
        List.of(
            new RecommendationCandidate(
                fatiguedL2, 0.0, RecommendationCandidate.Source.SPOTIFY_GENRE, "Genre", false));

    config.set("recommendations.relaxation.enabled", false);
    engine = new RecommendationEngine(plugin);
    List<RankedPick> disabledPicks =
        engine.scoreAndRankCandidatesV2(candidates, seed, profile, new Random(1));
    assertTrue(disabledPicks.isEmpty(), "With relaxation disabled, L2 candidate must not pass L0");
    engine.shutdown();

    config.set("recommendations.relaxation.enabled", true);
    engine = new RecommendationEngine(plugin);
    List<RankedPick> enabledPicks =
        engine.scoreAndRankCandidatesV2(candidates, seed, profile, new Random(1));
    assertEquals(1, enabledPicks.size(), "With relaxation enabled, L2 candidate should pass");
  }

  @Test
  @DisplayName("Level 3 relaxation yields candidates blocked at Level 2 (7 tracks / 10 mins ago)")
  void testLevel3RelaxationExpandsOverLevel2() {
    Track seed = makeTrack("seed", "Seed", "Artist Seed");
    Track t1 = makeTrack("t_l3", "L3 Song", "Artist L3");
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());

    // Played 7 tracks ago and 10 minutes ago:
    // Blocked at L2 (10 tracks / 15 min), eligible at L3 (5 tracks / 5 min)
    long now = System.currentTimeMillis();
    long tenMinsAgo = now - (10 * 60_000L);
    List<PlayerTasteProfile.FatigueEntry> fatigueList = new ArrayList<>();
    fatigueList.add(
        new PlayerTasteProfile.FatigueEntry(t1.id(), t1.artist(), t1.title(), tenMinsAgo));
    for (int i = 0; i < 7; i++) {
      fatigueList.add(
          new PlayerTasteProfile.FatigueEntry("dummy_" + i, "Dummy " + i, "Dummy Title " + i, now));
    }
    profile.restoreFatigue(fatigueList);

    List<RecommendationCandidate> candidates =
        List.of(
            new RecommendationCandidate(
                t1, 0.0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false));

    config.set("recommendations.relaxation.enabled", true);
    config.set("recommendations.relaxation.max-level", 2);
    engine = new RecommendationEngine(plugin);
    List<RankedPick> cappedAtL2 =
        engine.scoreAndRankCandidatesV2(candidates, seed, profile, new Random(1));
    assertTrue(cappedAtL2.isEmpty(), "Candidate played 7 tracks / 10m ago must be blocked at L2");
    engine.shutdown();

    config.set("recommendations.relaxation.max-level", 3);
    engine = new RecommendationEngine(plugin);
    List<RankedPick> allowedAtL3 =
        engine.scoreAndRankCandidatesV2(candidates, seed, profile, new Random(1));
    assertEquals(1, allowedAtL3.size(), "L3 relaxation must yield candidate played 7 tracks / 10m ago");
    assertEquals("t_l3", allowedAtL3.get(0).track().id());
  }

  @Test
  @DisplayName("recommendations.familiarity.* overrides baseline familiarity signal scores")
  void testFamiliarityWeightsHonored() {
    config.set("recommendations.mode-weights.similar.genre", 0.00);
    config.set("recommendations.mode-weights.similar.artist", 0.10);
    config.set("recommendations.mode-weights.similar.continuity", 0.00);
    config.set("recommendations.mode-weights.similar.familiarity", 0.90);
    config.set("recommendations.mode-weights.similar.quality", 0.00);
    config.set("recommendations.mode-weights.similar.novelty", 0.00);

    // Invert normal preference: give frequent-artist higher familiarity than liked-track
    config.set("recommendations.familiarity.liked-track", 0.10);
    config.set("recommendations.familiarity.frequent-artist", 0.95);

    Track seed = makeTrack("seed", "Seed", "Artist Seed");
    Track likedCand = makeTrack("liked_track", "Liked Song", "Unknown Artist");
    Track freqArtistCand = makeTrack("freq_track", "Unheard Song", "Favorite Artist");

    UUID playerUuid = UUID.randomUUID();
    PlayerTasteProfile profile = new PlayerTasteProfile(playerUuid);
    profile.ingestSpotifyArtists(List.of("Favorite Artist"), null);
    when(cache.getLikedTracksForPlayer(eq(playerUuid), anyInt())).thenReturn(List.of(likedCand));

    engine = new RecommendationEngine(plugin);
    List<RankedPick> picks =
        engine.scoreAndRankCandidatesV2(
            List.of(
                new RecommendationCandidate(
                    likedCand,
                    0.0,
                    RecommendationCandidate.Source.YOUTUBE_RADIO,
                    "Radio",
                    false),
                new RecommendationCandidate(
                    freqArtistCand,
                    0.0,
                    RecommendationCandidate.Source.YOUTUBE_RADIO,
                    "Radio",
                    false)),
            seed,
            profile,
            new Random(1));

    assertEquals(2, picks.size());
    assertEquals(
        "freq_track",
        picks.get(0).track().id(),
        "Custom familiarity weights (frequent-artist=0.95 > liked-track=0.10) must rank"
            + " frequent-artist first");
  }

  @Test
  @DisplayName("recommendations.telemetry.enabled=false suppresses logRecImpression calls")
  void testTelemetryDisabledSuppressesLogging() {
    config.set("recommendations.telemetry.enabled", false);
    engine = new RecommendationEngine(plugin);

    Track seed = makeTrack("seed", "Seed", "Artist Seed");
    Track cand = makeTrack("c1", "Clean Song", "Artist One");
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());

    List<RankedPick> picks =
        engine.scoreAndRankCandidatesV2(
            List.of(
                new RecommendationCandidate(
                    cand, 0.0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false)),
            seed,
            profile,
            new Random(1));

    assertEquals(1, picks.size());
    verify(cache, never())
        .logRecImpression(
            any(),
            anyLong(),
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            anyDouble(),
            any(),
            anyInt(),
            anyInt(),
            anyInt(),
            any(),
            any(),
            anyLong(),
            any(),
            any());
  }

  @Test
  @DisplayName("lastFive artist genres are populated in artistGenreMap for MMR diversity")
  void testLastFiveArtistGenresPopulatedForMmrDiversity() {
    config.set("recommendations.mmr-lambda", 0.50);
    // Disable genre/familiarity weight differences so both candidates have equal base heuristic
    // score
    config.set("recommendations.mode-weights.similar.genre", 0.00);
    config.set("recommendations.mode-weights.similar.artist", 0.25);
    config.set("recommendations.mode-weights.similar.continuity", 0.25);
    config.set("recommendations.mode-weights.similar.familiarity", 0.00);
    config.set("recommendations.mode-weights.similar.quality", 0.25);
    config.set("recommendations.mode-weights.similar.novelty", 0.25);

    GenreResolver genreResolver = mock(GenreResolver.class);
    when(genreResolver.getCachedGenres("Recent Pop Artist"))
        .thenReturn(List.of("synthpop", "dancepop", "electropop"));
    when(genreResolver.getCachedGenres("Same Genre Candidate"))
        .thenReturn(List.of("synthpop", "dancepop", "electropop"));
    when(genreResolver.getCachedGenres("Diverse Ambient Candidate"))
        .thenReturn(List.of("ambient", "classical", "drone"));

    engine = new RecommendationEngine(plugin, genreResolver);

    Track seed = makeTrack("seed", "Seed Song", "Seed Artist");
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());
    long now = System.currentTimeMillis();
    profile.restoreFatigue(
        List.of(
            new PlayerTasteProfile.FatigueEntry(
                "recent_1", "Recent Pop Artist", "Recent Song", now - 60_000L)));

    Track sameGenreTrack = makeTrack("same_genre", "Pop Track", "Same Genre Candidate");
    Track diverseGenreTrack = makeTrack("diff_genre", "Ambient Track", "Diverse Ambient Candidate");

    // Put sameGenreTrack FIRST so without lastFive genre lookup it would win tie-break
    List<RankedPick> picks =
        engine.scoreAndRankCandidatesV2(
            List.of(
                new RecommendationCandidate(
                    sameGenreTrack,
                    0.0,
                    RecommendationCandidate.Source.YOUTUBE_RADIO,
                    "Radio",
                    false),
                new RecommendationCandidate(
                    diverseGenreTrack,
                    0.0,
                    RecommendationCandidate.Source.YOUTUBE_RADIO,
                    "Radio",
                    false)),
            seed,
            profile,
            new Random(1));

    assertEquals(2, picks.size());
    assertEquals(
        "diff_genre",
        picks.get(0).track().id(),
        "MMR must penalize candidate sharing genre with lastFive artist and pick diverse genre"
            + " first");
    verify(genreResolver, atLeastOnce()).getCachedGenres("Recent Pop Artist");
  }

  @Test
  @DisplayName("stream-timeout-ms config controls hung stream timeout in gatherAndPickRanked")
  void testStreamTimeoutConfigHonored() throws Exception {
    config.set("recommendations.stream-timeout-ms", 150L);
    config.set("recommendations.total-timeout-ms", 500L);
    engine = new RecommendationEngine(plugin);

    Track seed = makeTrack("seed", "Seed", "Seed Artist");
    Track healthy = makeTrack("h1", "Healthy", "Healthy Artist");
    CompletableFuture<List<RecommendationCandidate>> hung = new CompletableFuture<>();
    CompletableFuture<List<RecommendationCandidate>> ok =
        CompletableFuture.completedFuture(
            List.of(
                new RecommendationCandidate(
                    healthy,
                    0.0,
                    RecommendationCandidate.Source.YOUTUBE_RADIO,
                    "Radio",
                    false)));

    long start = System.currentTimeMillis();
    List<RankedPick> picks =
        engine.gatherAndPickRanked(List.of(hung, ok), seed, new PlayerTasteProfile(UUID.randomUUID()))
            .get(2000, TimeUnit.MILLISECONDS);
    long elapsed = System.currentTimeMillis() - start;

    assertEquals(1, picks.size());
    assertEquals("h1", picks.get(0).track().id());
    assertTrue(
        elapsed < 1000,
        "Configured 150ms stream timeout should resolve far faster than default 3000ms (was "
            + elapsed
            + "ms)");
  }

  @Test
  @DisplayName(
      "ranker.min-labeled-outcomes gates production blending while keeping shadow evaluation"
          + " active")
  void testRankerMinLabeledOutcomesGating() {
    config.set("recommendations.ranker.shadow", false);
    config.set("recommendations.ranker.blend-alpha", 1.0);
    config.set("recommendations.ranker.min-labeled-outcomes", 2000);
    config.set("recommendations.telemetry.enabled", true);

    engine = new RecommendationEngine(plugin);
    // Strongly favor cand_low in learned ranker so blending flips the winner
    String weightsJson =
        "{\"version\":\"v1\",\"intercept\":0.0,\"weights\":{\"novelty\":10.0,\"artist_affinity\":-10.0}}";
    assertTrue(engine.learnedRanker().loadFromJson(weightsJson));

    Track seed = makeTrack("seed", "Seed", "Seed Artist");
    Track favTrack = makeTrack("cand_fav", "Fav Song", "Fav Artist");
    Track novelTrack = makeTrack("cand_novel", "Novel Song", "Unknown Artist");

    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID());
    profile.ingestSpotifyArtists(List.of("Fav Artist"), null);

    List<RecommendationCandidate> candidates =
        List.of(
            new RecommendationCandidate(
                favTrack, 0.0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false),
            new RecommendationCandidate(
                novelTrack, 0.0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false));

    // 1. Below min-labeled-outcomes (500 < 2000): heuristic wins, logged as shadow:v1
    TrackCache.TelemetryStats belowStats =
        new TrackCache.TelemetryStats(
            1000, 1000, 0, 1000, 0, 500, 400, 50, 50, 0.8, 0.1, 10L, 20L, Map.of(), Map.of(),
            Map.of());
    when(cache.getRecommendationStats(anyInt())).thenReturn(belowStats);

    List<RankedPick> gatedPicks =
        engine.scoreAndRankCandidatesV2(candidates, seed, profile, new Random(1));
    assertEquals("cand_fav", gatedPicks.get(0).track().id());

    ArgumentCaptor<String> modelVerCaptor = ArgumentCaptor.forClass(String.class);
    @SuppressWarnings({"unchecked", "rawtypes"})
    ArgumentCaptor<List<TrackCache.CandidateTelemetry>> telemCaptor =
        ArgumentCaptor.forClass(List.class);
    verify(cache, times(1))
        .logRecImpression(
            anyString(),
            anyLong(),
            any(),
            any(),
            any(),
            anyString(),
            modelVerCaptor.capture(),
            anyString(),
            anyString(),
            anyDouble(),
            anyString(),
            anyInt(),
            anyInt(),
            anyInt(),
            anyString(),
            anyString(),
            anyLong(),
            anyString(),
            telemCaptor.capture());
    assertEquals("shadow:v1", modelVerCaptor.getValue());
    assertNotNull(
        telemCaptor.getValue().get(0).learnedScore(),
        "Shadow learned score must still be computed and logged when gated");

    // 2. At/above min-labeled-outcomes (2500 >= 2000): learned ranker blends into production picks
    TrackCache.TelemetryStats aboveStats =
        new TrackCache.TelemetryStats(
            3000, 3000, 0, 3000, 0, 2500, 2000, 250, 250, 0.8, 0.1, 10L, 20L, Map.of(), Map.of(),
            Map.of());
    when(cache.getRecommendationStats(anyInt())).thenReturn(aboveStats);

    List<RankedPick> blendedPicks =
        engine.scoreAndRankCandidatesV2(candidates, seed, profile, new Random(1));
    assertEquals("cand_novel", blendedPicks.get(0).track().id());
  }

  @Test
  void measuredShortlistWidensWithoutOverridingTheConfiguredLimit() {
    config.set("recommendations.softmax-temperature", 0.08);
    config.set("recommendations.telemetry.enabled", true);
    config.set("recommendations.adaptive-variety", true);
    engine = new RecommendationEngine(plugin);
    var seed = makeTrack("seed", "Start", "First");
    var pool = new ArrayList<RecommendationCandidate>();
    var features = new java.util.HashMap<String, TrackCache.TrackFeatures>();
    var measured = new TrackCache.TrackFeatures(null, null, null, 0.5, 0);
    features.put(seed.id(), measured);
    for (int i = 0; i < 18; i++) {
      Track track = makeTrack("song" + i, "Track " + i, "Artist " + i);
      pool.add(new RecommendationCandidate(track, 0, RecommendationCandidate.Source.DISCOVERY, "", true));
      features.put(track.id(), measured);
    }
    when(cache.getTrackFeaturesBatch(anyCollection())).thenReturn(features);
    List<Long> supported = new ArrayList<>();
    doAnswer(invocation -> {
      List<TrackCache.CandidateTelemetry> rows = invocation.getArgument(18);
      supported.add(rows.stream().filter(row -> row.selectionProbability() > 0).count());
      return null;
    }).when(cache).logRecImpression(anyString(), anyLong(), any(), any(), any(), anyString(),
        anyString(), anyString(), anyString(), anyDouble(), anyString(), anyInt(), anyInt(),
        anyInt(), anyString(), anyString(), anyLong(), anyString(), anyList());

    var profile = new PlayerTasteProfile(UUID.randomUUID());
    engine.scoreAndRankCandidatesV2(pool, seed, profile, new Random(1));
    features.remove("song1");
    engine.scoreAndRankCandidatesV2(pool, seed, profile, new Random(1));
    features.put("song1", measured);
    config.set("recommendations.softmax-top-k", 8);
    engine.scoreAndRankCandidatesV2(pool, seed, profile, new Random(1));
    assertEquals(List.of(15L, 12L, 8L), supported);
  }
}
