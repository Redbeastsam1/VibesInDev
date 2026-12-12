package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.audio.YtDlpManager;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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
}
