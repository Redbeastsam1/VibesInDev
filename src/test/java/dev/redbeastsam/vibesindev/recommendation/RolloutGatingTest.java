package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.List;
import java.util.UUID;
import org.bukkit.configuration.file.FileConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

public class RolloutGatingTest {
  private VibesInDevPlugin plugin;
  private FileConfiguration config;
  private RecommendationEngine engine;
  private RecommendationManager manager;

  @BeforeEach
  void setUp() {
    plugin = mock(VibesInDevPlugin.class);
    config = mock(FileConfiguration.class);

    when(plugin.getConfig()).thenReturn(config);
    when(config.getDouble(anyString(), anyDouble())).thenAnswer(inv -> inv.getArgument(1));
    when(config.getInt(anyString(), anyInt())).thenAnswer(inv -> inv.getArgument(1));
    when(config.getLong(anyString(), anyLong())).thenAnswer(inv -> inv.getArgument(1));
    when(config.getBoolean(anyString(), anyBoolean())).thenAnswer(inv -> inv.getArgument(1));

    engine = new RecommendationEngine(plugin);
    when(plugin.recommendations()).thenReturn(manager);
  }

  @AfterEach
  void tearDown() {
    if (engine != null) {
      engine.shutdown();
    }
  }

  @Test
  @DisplayName("scoreAndRankCandidates always runs Engine v2 unconditionally (no legacy v1 path)")
  void testEngineV2AlwaysActiveForSoloAndParty() {
    when(config.getDouble("recommendations.softmax-temperature", 0.08)).thenReturn(0.0);
    when(config.getDouble("recommendations.modes.familiar", 0.30)).thenReturn(0.0);
    when(config.getDouble("recommendations.modes.similar", 0.50)).thenReturn(1.0);
    when(config.getDouble("recommendations.modes.explore", 0.20)).thenReturn(0.0);

    Track seed = new Track("seed", "Seed", "Artist A", 180L, "url0");
    Track cand = new Track("c1", "Track 1", "Artist B", 180L, "url1");
    RecommendationCandidate candidate =
        new RecommendationCandidate(
            cand, 0.0, RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false);

    PlayerTasteProfile solo = new PlayerTasteProfile(UUID.randomUUID());
    List<RankedPick> soloPicks = engine.scoreAndRankCandidates(List.of(candidate), seed, solo);
    assertEquals(1, soloPicks.size());
    assertTrue(soloPicks.get(0).reason().contains("YOUTUBE_RADIO"));

    PlayerTasteProfile p1 = new PlayerTasteProfile(UUID.randomUUID());
    PlayerTasteProfile p2 = new PlayerTasteProfile(UUID.randomUUID());
    PlayerTasteProfile partyBlend = PlayerTasteProfile.blend(UUID.randomUUID(), List.of(p1, p2));
    List<RankedPick> partyPicks =
        engine.scoreAndRankCandidates(List.of(candidate), seed, partyBlend);
    assertEquals(1, partyPicks.size());
    assertTrue(partyPicks.get(0).reason().contains("YOUTUBE_RADIO"));
  }

  @Test
  @DisplayName("Explainability reason string contains mode, source, and top 2 contributing terms")
  void testExplainabilityReasonFormat() {
    double[] weights = new double[] {0.30, 0.20, 0.25, 0.05, 0.10, 0.10};

    String reason =
        RecommendationEngine.buildExplainabilityReason(
            RecommendationMode.SIMILAR,
            RecommendationCandidate.Source.YOUTUBE_RADIO,
            0.90,
            true, // genre contribution = 0.27
            0.20, // artist contribution = 0.04
            0.80, // continuity contribution = 0.20
            0.00, // familiarity contribution = 0.00
            1.00, // quality contribution = 0.10
            0.50, // novelty contribution = 0.05
            weights);

    assertNotNull(reason);
    assertTrue(reason.contains("SIMILAR mode via YOUTUBE_RADIO"), "Must contain mode and source");
    assertTrue(reason.contains("genre match"), "Must contain highest factor");
    assertTrue(reason.contains("vibe continuity"), "Must contain second highest factor");
  }

  @Test
  @DisplayName(
      "RecommendationManager correctly stores and retrieves lastAutoplayPick for player and party")
  void testLastAutoplayPickStorageAndRetrieval() {
    RecommendationManager recManager = new RecommendationManager(plugin);
    UUID playerUuid = UUID.randomUUID();
    UUID partyUuid = UUID.randomUUID();

    Track track = new Track("vid_1", "Test Song", "Test Artist", 180, "url");
    RankedPick pick =
        new RankedPick(
            track,
            RecommendationMode.SIMILAR,
            RecommendationCandidate.Source.YOUTUBE_RADIO,
            "Test reason",
            0.85);

    assertNull(recManager.getLastAutoplayPick(playerUuid));

    recManager.setLastAutoplayPick(playerUuid, pick);
    assertEquals(pick, recManager.getLastAutoplayPick(playerUuid));

    recManager.setLastAutoplayPick(partyUuid, pick);
    assertEquals(pick, recManager.getLastAutoplayPick(partyUuid));
  }
}
