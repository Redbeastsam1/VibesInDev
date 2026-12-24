package dev.redbeastsam.vibesindev.cache;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.recommendation.PlayerTasteProfile;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.configuration.file.FileConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecommendationDaoBatchTest {

  private static String sqliteUrl(Path tempDir, String fileName) {
    return "jdbc:sqlite:" + tempDir.resolve(fileName).toAbsolutePath();
  }

  private static void createSchema(SqliteConnectionPool pool) throws Exception {
    try (Connection conn = pool.getConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS track_features ("
              + "track_id TEXT PRIMARY KEY, "
              + "loudness REAL, "
              + "dynamic_range REAL, "
              + "bpm REAL, "
              + "energy REAL, "
              + "activity REAL, "
              + "computed_at INTEGER)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS rec_impressions ("
              + "impression_id TEXT PRIMARY KEY, "
              + "ts INTEGER NOT NULL, "
              + "player_uuid TEXT NOT NULL, "
              + "party_uuid TEXT, "
              + "seed_track_id TEXT, "
              + "engine_version TEXT NOT NULL, "
              + "model_version TEXT, "
              + "requested_mode TEXT, "
              + "effective_mode TEXT, "
              + "mode_probability REAL, "
              + "mode_fallbacks_json TEXT, "
              + "relaxation_level INTEGER DEFAULT 0, "
              + "raw_candidates INTEGER, "
              + "eligible_candidates INTEGER, "
              + "rejection_counts_json TEXT, "
              + "provider_status_json TEXT, "
              + "latency_ms INTEGER, "
              + "selected_track_id TEXT, "
              + "completion REAL, "
              + "outcome TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS rec_candidates ("
              + "impression_id TEXT NOT NULL, "
              + "track_id TEXT NOT NULL, "
              + "rank INTEGER, "
              + "source TEXT, "
              + "score REAL, "
              + "heuristic_score REAL, "
              + "learned_score REAL, "
              + "selection_probability REAL, "
              + "selected INTEGER NOT NULL DEFAULT 0, "
              + "features_json TEXT, "
              + "PRIMARY KEY (impression_id, track_id))");
    }
  }

  private static void insertImpressionAndCandidates(
      SqliteConnectionPool pool,
      String impressionId,
      long ts,
      Double completion,
      String outcome,
      String selectedTrackId,
      double selectedProb,
      String selectedFeaturesJson,
      String unselectedTrackId)
      throws Exception {
    try (Connection conn = pool.getConnection()) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO rec_impressions (impression_id, ts, player_uuid, engine_version,"
                  + " selected_track_id, completion, outcome) VALUES (?, ?, ?, 'v2', ?, ?, ?)")) {
        ps.setString(1, impressionId);
        ps.setLong(2, ts);
        ps.setString(3, UUID.randomUUID().toString());
        ps.setString(4, selectedTrackId);
        if (completion != null) {
          ps.setDouble(5, completion);
        } else {
          ps.setNull(5, java.sql.Types.REAL);
        }
        if (outcome != null) {
          ps.setString(6, outcome);
        } else {
          ps.setNull(6, java.sql.Types.VARCHAR);
        }
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO rec_candidates (impression_id, track_id, rank, source, score,"
                  + " heuristic_score, selection_probability, selected, features_json) VALUES (?,"
                  + " ?, ?, 'SPOTIFY', 0.8, 0.8, ?, ?, ?)")) {
        ps.setString(1, impressionId);
        ps.setString(2, selectedTrackId);
        ps.setInt(3, 1);
        ps.setDouble(4, selectedProb);
        ps.setInt(5, 1);
        ps.setString(6, selectedFeaturesJson);
        ps.addBatch();

        ps.setString(1, impressionId);
        ps.setString(2, unselectedTrackId);
        ps.setInt(3, 2);
        ps.setDouble(4, 1.0 - selectedProb);
        ps.setInt(5, 0);
        ps.setString(6, "{\"unselected\":true}");
        ps.addBatch();

        ps.executeBatch();
      }
    }
  }

  @Test
  void getTrackFeaturesBatchHandlesEmptyChunkingAndMissingIds(@TempDir Path tempDir)
      throws Exception {
    Class.forName("org.sqlite.JDBC");
    try (SqliteConnectionPool pool = new SqliteConnectionPool(sqliteUrl(tempDir, "batch.db"))) {
      createSchema(pool);
      RecommendationDao dao = new RecommendationDao(pool, Logger.getLogger("BatchTest"));

      assertTrue(dao.getTrackFeaturesBatch(null).isEmpty());
      assertTrue(dao.getTrackFeaturesBatch(Collections.emptyList()).isEmpty());
      assertTrue(dao.getTrackFeaturesBatch(List.of("", "   ")).isEmpty());

      // Insert 1,105 tracks to exercise multiple chunks of <= 500 IDs (500 + 500 + 105)
      int totalTracks = 1105;
      List<String> queryIds = new ArrayList<>(totalTracks + 10);
      try (Connection conn = pool.getConnection();
          PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO track_features (track_id, loudness, dynamic_range, bpm, energy,"
                      + " computed_at) VALUES (?, ?, ?, ?, ?, ?)")) {
        for (int i = 0; i < totalTracks; i++) {
          String id = "trk_" + i;
          ps.setString(1, id);
          if (i % 2 == 0) {
            ps.setDouble(2, -14.0);
            ps.setDouble(3, 6.5);
            ps.setDouble(4, 120.0);
          } else {
            ps.setNull(2, java.sql.Types.REAL);
            ps.setNull(3, java.sql.Types.REAL);
            ps.setNull(4, java.sql.Types.REAL);
          }
          ps.setDouble(5, (i % 100) / 100.0);
          ps.setLong(6, 1000L + i);
          ps.addBatch();
          queryIds.add(id);
        }
        ps.executeBatch();
      }

      // Add duplicates, blanks, nulls, and missing IDs
      queryIds.add("trk_0");
      queryIds.add("trk_500");
      queryIds.add("missing_track");
      queryIds.add(null);
      queryIds.add("  ");

      Map<String, TrackCache.TrackFeatures> batch = dao.getTrackFeaturesBatch(queryIds);
      assertEquals(totalTracks, batch.size());
      assertFalse(batch.containsKey("missing_track"));

      TrackCache.TrackFeatures even = batch.get("trk_0");
      assertNotNull(even);
      assertEquals(-14.0, even.loudness());
      assertEquals(6.5, even.dynamicRange());
      assertEquals(120.0, even.bpm());
      assertEquals(0.0, even.energy(), 1e-9);

      TrackCache.TrackFeatures odd = batch.get("trk_1001");
      assertNotNull(odd);
      assertNull(odd.loudness());
      assertNull(odd.dynamicRange());
      assertNull(odd.bpm());
      assertEquals(0.01, odd.energy(), 1e-9);
    }
  }

  @Test
  void getLabeledTrainingSamplesFiltersOrdersAndLimitsCorrectly(@TempDir Path tempDir)
      throws Exception {
    Class.forName("org.sqlite.JDBC");
    try (SqliteConnectionPool pool = new SqliteConnectionPool(sqliteUrl(tempDir, "samples.db"))) {
      createSchema(pool);
      RecommendationDao dao = new RecommendationDao(pool, Logger.getLogger("SamplesTest"));

      long now = System.currentTimeMillis();
      long dayMs = 86_400_000L;

      // Included: newest (1 day ago)
      insertImpressionAndCandidates(
          pool, "imp_newest", now - dayMs, 0.95, "COMPLETED", "t1", 0.72, "{\"f\":1}", "u1");
      // Included: older (3 days ago), null completion -> coalesced to 0.0
      insertImpressionAndCandidates(
          pool, "imp_older", now - 3 * dayMs, null, "SKIPPED_EARLY", "t2", 0.45, "{\"f\":2}", "u2");
      // Excluded: outside 7-day window (10 days ago)
      insertImpressionAndCandidates(
          pool, "imp_too_old", now - 10 * dayMs, 1.0, "COMPLETED", "t3", 0.80, "{\"f\":3}", "u3");
      // Excluded: null outcome
      insertImpressionAndCandidates(
          pool, "imp_no_outcome", now - dayMs, 0.50, null, "t4", 0.60, "{\"f\":4}", "u4");

      assertTrue(dao.getLabeledTrainingSamples(7, 0).isEmpty());

      List<TrackCache.TrainingSample> samples = dao.getLabeledTrainingSamples(7, 10);
      assertEquals(2, samples.size());

      TrackCache.TrainingSample first = samples.get(0);
      assertEquals("{\"f\":1}", first.featuresJson());
      assertEquals(0.72, first.selectionProbability(), 1e-9);
      assertEquals(0.95, first.completion(), 1e-9);
      assertEquals("COMPLETED", first.outcome());

      TrackCache.TrainingSample second = samples.get(1);
      assertEquals("{\"f\":2}", second.featuresJson());
      assertEquals(0.45, second.selectionProbability(), 1e-9);
      assertEquals(0.0, second.completion(), 1e-9);
      assertEquals("SKIPPED_EARLY", second.outcome());

      List<TrackCache.TrainingSample> limited = dao.getLabeledTrainingSamples(7, 1);
      assertEquals(1, limited.size());
      assertEquals("COMPLETED", limited.get(0).outcome());
    }
  }

  @Test
  void trackCacheDelegatesBatchFeaturesAndTrainingSamples(@TempDir Path tempDir) {
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    when(plugin.getDataFolder()).thenReturn(tempDir.toFile());
    when(plugin.getLogger()).thenReturn(Logger.getLogger("TrackCacheDelegationTest"));

    FileConfiguration config = mock(FileConfiguration.class);
    when(config.getBoolean("cache.enabled", true)).thenReturn(true);
    when(config.getString("cache.directory", "cache")).thenReturn("cache");
    when(config.getString("cache.raw-directory", "raw")).thenReturn("raw");
    when(config.getBoolean("cache.cleanup-enabled", true)).thenReturn(false);
    when(plugin.getConfig()).thenReturn(config);

    try (TrackCache cache = new TrackCache(plugin)) {
      cache.saveTrackFeatures("trk_a", null, null, null, 0.65);
      cache.saveTrackFeatures("trk_b", -12.0, 5.0, 128.0, 0.80);

      Map<String, TrackCache.TrackFeatures> features =
          cache.getTrackFeaturesBatch(List.of("trk_a", "trk_b", "trk_missing"));
      assertEquals(2, features.size());
      assertEquals(0.65, features.get("trk_a").energy(), 1e-9);
      assertEquals(0.80, features.get("trk_b").energy(), 1e-9);

      long now = System.currentTimeMillis();
      cache.logRecImpression(
          "imp_cache_1",
          now,
          UUID.randomUUID(),
          null,
          "seed_1",
          "v2",
          "m1",
          "RADIO",
          "RADIO",
          1.0,
          "[]",
          0,
          2,
          2,
          "{}",
          "{}",
          10L,
          "trk_a",
          List.of(
              new TrackCache.CandidateTelemetry(
                  "trk_a", 1, "SPOTIFY", 0.9, 0.9, null, 0.85, true, "{\"energy\":0.65}"),
              new TrackCache.CandidateTelemetry(
                  "trk_b", 2, "SPOTIFY", 0.5, 0.5, null, 0.15, false, "{\"energy\":0.80}")));
      cache.updateRecImpressionOutcome("imp_cache_1", 1.0, "COMPLETED");
      cache.shutdown();

      // Re-open to query persisted training samples cleanly
      try (TrackCache reopened = new TrackCache(plugin)) {
        List<TrackCache.TrainingSample> samples = reopened.getLabeledTrainingSamples(7, 10);
        assertEquals(1, samples.size());
        assertEquals("{\"energy\":0.65}", samples.get(0).featuresJson());
        assertEquals(0.85, samples.get(0).selectionProbability(), 1e-9);
        assertEquals(1.0, samples.get(0).completion(), 1e-9);
        assertEquals("COMPLETED", samples.get(0).outcome());
      }
    }
  }

  @Test
  void weightedAndLegacyArtistLinksSurviveTheSameProfileRoundTrip(@TempDir Path dir)
      throws Exception {
    try (var pool = new SqliteConnectionPool(sqliteUrl(dir, "artist.db"))) {
      try (var conn = pool.getConnection(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE player_taste_profiles (player_uuid TEXT PRIMARY KEY,"
            + " affinities_json TEXT, genres_json TEXT, dislikes_json TEXT, lineage_json TEXT,"
            + " last_sync INTEGER, genre_mass_json TEXT, affinity_ts_json TEXT, explore_ratio REAL)");
      }
      var dao = new RecommendationDao(pool, Logger.getAnonymousLogger());
      var id = UUID.randomUUID();
      var profile = new PlayerTasteProfile(id);
      profile.registerLineage("Original", "Weak", 0.12);
      profile.registerLineage("Original", "Strong");
      dao.saveTasteProfile(id, "{}", "{}", "{}", profile.exportLineageJson(), 0, "{}", "{}", 0.2);
      var after = new PlayerTasteProfile(id);
      after.restoreFromSnapshot(dao.loadTasteProfile(id));
      assertEquals(0.12, after.getConnectedArtistsWithStrengths("weak").get("original"));
      assertEquals(0.12, after.getConnectedArtistsWithStrengths("original").get("weak"));
      assertEquals(1.0, after.getConnectedArtistsWithStrengths("strong").get("original"));
      assertEquals(1.0, after.getConnectedArtistsWithStrengths("original").get("strong"));
    }
  }
}
