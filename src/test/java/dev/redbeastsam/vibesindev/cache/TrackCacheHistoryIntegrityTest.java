package dev.redbeastsam.vibesindev.cache;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.recommendation.RecommendationManager.Outcome;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.bukkit.configuration.file.FileConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class TrackCacheHistoryIntegrityTest {

  private static VibesInDevPlugin mockPlugin(Path tempDir, double maxSizeGb) {
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    when(plugin.getDataFolder()).thenReturn(tempDir.toFile());
    when(plugin.getLogger()).thenReturn(Logger.getLogger("TrackCacheHistoryIntegrityTest"));

    FileConfiguration config = mock(FileConfiguration.class);
    when(config.getBoolean("cache.enabled", true)).thenReturn(true);
    when(config.getString("cache.directory", "cache")).thenReturn("cache");
    when(config.getString("cache.raw-directory", "raw")).thenReturn("raw");
    when(config.getBoolean("cache.cleanup-enabled", true)).thenReturn(true);
    when(config.getDouble("cache.max-size-gb", 20.0)).thenReturn(maxSizeGb);
    when(config.getInt("playback.history-limit", 50)).thenReturn(50);
    when(plugin.getConfig()).thenReturn(config);
    return plugin;
  }

  @Test
  void historyAndLikesSurviveInvalidate(@TempDir Path tempDir) throws IOException {
    VibesInDevPlugin plugin = mockPlugin(tempDir, 20.0);
    UUID playerUuid = UUID.randomUUID();
    Track track = new Track("trk_inv_1", "Song One", "Artist One", 180, "https://youtu.be/trk_inv_1");

    try (TrackCache cache = new TrackCache(plugin)) {
      Files.write(cache.audio(track.id()), new byte[] {1, 2, 3, 4});
      cache.writeMetadata(track);
      cache.persistHistory(playerUuid, track);
      cache.recordTrackLiked(playerUuid, track.id(), true);

      assertTrue(cache.hasAudio(track.id()));

      cache.invalidate(track.id());

      assertFalse(cache.hasAudio(track.id()));
      assertFalse(Files.exists(cache.audio(track.id())));
      assertTrue(cache.isTrackLiked(playerUuid, track.id()));

      List<Track> history = cache.loadHistory(playerUuid);
      assertEquals(1, history.size());
      assertEquals(track.id(), history.get(0).id());
      assertEquals(track.title(), history.get(0).title());

      List<Track> liked = cache.getLikedTracksForPlayer(playerUuid, 10);
      assertEquals(1, liked.size());
      assertEquals(track.id(), liked.get(0).id());

      List<Track> topPlayed = cache.getTopPlayedTracksForPlayer(playerUuid, 10, 86_400_000L);
      assertEquals(1, topPlayed.size());
      assertEquals(track.id(), topPlayed.get(0).id());
    }
  }

  @Test
  void historyAndLikesSurviveCleanupOldTracksEviction(@TempDir Path tempDir) throws Exception {
    // 1 KiB cache cap so 2 KiB files trigger LRU eviction
    double tinyCapGb = 1024.0 / (1024.0 * 1024.0 * 1024.0);
    VibesInDevPlugin plugin = mockPlugin(tempDir, tinyCapGb);
    UUID playerUuid = UUID.randomUUID();

    Track oldTrack = new Track("trk_old", "Old Song", "Old Artist", 200, "https://youtu.be/trk_old");
    Track newTrack = new Track("trk_new", "New Song", "New Artist", 210, "https://youtu.be/trk_new");

    try (TrackCache cache = new TrackCache(plugin)) {
      Files.write(cache.audio(oldTrack.id()), new byte[1500]);
      cache.writeMetadata(oldTrack);
      cache.persistHistory(playerUuid, oldTrack);
      cache.recordTrackLiked(playerUuid, oldTrack.id(), true);

      Thread.sleep(5);

      Files.write(cache.audio(newTrack.id()), new byte[900]);
      cache.writeMetadata(newTrack);
      cache.persistHistory(playerUuid, newTrack);

      cache.cleanupOldTracks(newTrack.id());

      // Wait or call cleanupOldTracks(null) directly to bypass cooldown and force deterministic check
      cache.cleanupOldTracks(null);

      assertFalse(Files.exists(cache.audio(oldTrack.id())));
      assertFalse(cache.hasAudio(oldTrack.id()));

      // Both history and like on evicted oldTrack must remain intact
      assertTrue(cache.isTrackLiked(playerUuid, oldTrack.id()));
      List<Track> history = cache.loadHistory(playerUuid);
      assertTrue(history.stream().anyMatch(t -> t.id().equals(oldTrack.id())));
      assertTrue(history.stream().anyMatch(t -> t.id().equals(newTrack.id())));

      List<Track> liked = cache.getLikedTracksForPlayer(playerUuid, 10);
      assertEquals(1, liked.size());
      assertEquals(oldTrack.id(), liked.get(0).id());
    }
  }

  @Test
  void historySurvivesZeroByteCleanupAndValidateCacheReload(@TempDir Path tempDir)
      throws IOException {
    VibesInDevPlugin plugin = mockPlugin(tempDir, 20.0);
    UUID playerUuid = UUID.randomUUID();
    Track track = new Track("trk_zero", "Zero Song", "Zero Artist", 150, "https://youtu.be/trk_zero");

    try (TrackCache cache = new TrackCache(plugin)) {
      Files.write(cache.audio(track.id()), new byte[0]);
      cache.writeMetadata(track);
      cache.persistHistory(playerUuid, track);
      cache.recordTrackLiked(playerUuid, track.id(), true);

      assertFalse(cache.hasAudio(track.id()));
      assertFalse(Files.exists(cache.audio(track.id())));
    }

    // Re-open cache so validateCache() runs against DB row with missing .ogg
    try (TrackCache reopened = new TrackCache(plugin)) {
      assertTrue(reopened.isTrackLiked(playerUuid, track.id()));
      List<Track> history = reopened.loadHistory(playerUuid);
      assertEquals(1, history.size());
      assertEquals(track.id(), history.get(0).id());
    }
  }

  @Test
  void migratesLegacyDatabaseWithOnDeleteCascadePreservingHistory(@TempDir Path tempDir)
      throws Exception {
    Path cacheDir = tempDir.resolve("cache");
    Files.createDirectories(cacheDir);
    Path dbFile = cacheDir.resolve("metadata.db");
    String dbUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();

    UUID playerUuid = UUID.randomUUID();
    String trackId = "legacy_trk_1";

    Class.forName("org.sqlite.JDBC");
    try (Connection conn = DriverManager.getConnection(dbUrl);
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA foreign_keys = ON;");
      stmt.execute(
          "CREATE TABLE tracks (id TEXT PRIMARY KEY, title TEXT, artist TEXT, duration INTEGER,"
              + " source TEXT, last_used INTEGER)");
      stmt.execute(
          "CREATE TABLE player_history ("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "player_uuid TEXT NOT NULL, "
              + "track_id TEXT NOT NULL, "
              + "played_at INTEGER NOT NULL, "
              + "liked INTEGER DEFAULT 0, "
              + "skipped INTEGER DEFAULT 0, "
              + "FOREIGN KEY (track_id) REFERENCES tracks(id) ON DELETE CASCADE)");
      stmt.execute(
          "CREATE INDEX idx_player_history_uuid ON player_history(player_uuid, played_at DESC)");
      stmt.execute(
          "INSERT INTO tracks (id, title, artist, duration, source, last_used) VALUES ('"
              + trackId
              + "', 'Legacy Title', 'Legacy Artist', 120, 'https://youtu.be/legacy', 1000)");
      stmt.execute(
          "INSERT INTO player_history (player_uuid, track_id, played_at, liked, skipped) VALUES ('"
              + playerUuid
              + "', '"
              + trackId
              + "', 5000, 1, 0)");
    }

    VibesInDevPlugin plugin = mockPlugin(tempDir, 20.0);
    try (TrackCache cache = new TrackCache(plugin)) {
      try (Connection conn = cache.getConnection();
          Statement stmt = conn.createStatement();
          ResultSet rs =
              stmt.executeQuery(
                  "SELECT sql FROM sqlite_master WHERE type='table' AND name='player_history'")) {
        assertTrue(rs.next());
        String schemaSql = rs.getString("sql");
        assertNotNull(schemaSql);
        assertFalse(schemaSql.toUpperCase().contains("ON DELETE CASCADE"));
      }

      // Even after validateCache() ran at startup (no .ogg file), history and likes must survive
      assertTrue(cache.isTrackLiked(playerUuid, trackId));
      List<Track> history = cache.loadHistory(playerUuid);
      assertEquals(1, history.size());
      assertEquals("Legacy Title", history.get(0).title());
    }
  }

  @Test
  void recordTrackLikedWorksWithoutPriorTracksRow(@TempDir Path tempDir) {
    VibesInDevPlugin plugin = mockPlugin(tempDir, 20.0);
    UUID playerUuid = UUID.randomUUID();
    String trackId = "unseen_track_123";

    try (TrackCache cache = new TrackCache(plugin)) {
      cache.recordTrackLiked(playerUuid, trackId, true);

      assertTrue(cache.isTrackLiked(playerUuid, trackId));
      List<Track> liked = cache.getLikedTracksForPlayer(playerUuid, 10);
      assertEquals(1, liked.size());
      assertEquals(trackId, liked.get(0).id());
    }
  }

  @Test
  void sanitizeFileIdPreventsPathTraversalAndTemplateInjection(@TempDir Path tempDir) {
    VibesInDevPlugin plugin = mockPlugin(tempDir, 20.0);
    try (TrackCache cache = new TrackCache(plugin)) {
      Path audioDir = cache.audioDirectory().normalize();

      Path p1 = cache.audio("../../etc/passwd");
      assertTrue(p1.startsWith(audioDir));
      assertEquals(audioDir, p1.getParent());

      Path p2 = cache.audio("foo/bar\\baz%(ext)s");
      assertTrue(p2.startsWith(audioDir));
      assertFalse(p2.getFileName().toString().contains("%"));

      assertThrows(IllegalArgumentException.class, () -> cache.audio(".."));
      assertThrows(IllegalArgumentException.class, () -> cache.audio("   "));
      assertThrows(IllegalArgumentException.class, () -> cache.audio(null));
    }
  }

  @Test
  void hasAudioIsPureFilesystemCheckAndWorksWithClosedPool(@TempDir Path tempDir)
      throws Exception {
    VibesInDevPlugin plugin = mockPlugin(tempDir, 20.0);
    Track track =
        new Track("trk_fs_1", "FS Song", "FS Artist", 120, "https://youtu.be/trk_fs_1");
    TrackCache cache = new TrackCache(plugin);
    try {
      Path audioFile = cache.audio(track.id());
      Files.write(audioFile, new byte[] {1, 2, 3, 4});
      cache.writeMetadata(track);

      long initialLastUsed = 12_000L;
      try (Connection conn = cache.getConnection();
          PreparedStatement ps =
              conn.prepareStatement("UPDATE tracks SET last_used = ? WHERE id = ?")) {
        ps.setLong(1, initialLastUsed);
        ps.setString(2, track.id());
        ps.executeUpdate();
      }
      FileTime initialMtime = FileTime.fromMillis(initialLastUsed);
      Files.setLastModifiedTime(audioFile, initialMtime);

      assertTrue(cache.hasAudio(track.id()));

      try (Connection conn = cache.getConnection();
          PreparedStatement ps =
              conn.prepareStatement("SELECT last_used FROM tracks WHERE id = ?")) {
        ps.setString(1, track.id());
        try (ResultSet rs = ps.executeQuery()) {
          assertTrue(rs.next());
          assertEquals(initialLastUsed, rs.getLong("last_used"));
        }
      }
      assertEquals(initialMtime, Files.getLastModifiedTime(audioFile));
    } finally {
      cache.shutdown();
    }

    assertTrue(cache.hasAudio(track.id()));
  }

  @Test
  void touchAudioUsageUpdatesLastUsedAsyncAndThrottles(@TempDir Path tempDir) throws Exception {
    VibesInDevPlugin plugin = mockPlugin(tempDir, 20.0);
    Track track =
        new Track("trk_touch_1", "Touch Song", "Touch Artist", 120, "https://youtu.be/trk_touch_1");

    try (TrackCache cache = new TrackCache(plugin)) {
      Path audioFile = cache.audio(track.id());
      Files.write(audioFile, new byte[] {1, 2, 3, 4});
      long initialMtimeMs = 1_700_000_000_000L;
      Files.setLastModifiedTime(audioFile, FileTime.fromMillis(initialMtimeMs));

      try (Connection conn = cache.getConnection();
          PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO tracks (id, title, artist, duration, source, last_used) VALUES"
                      + " (?, ?, ?, ?, ?, ?)")) {
        ps.setString(1, track.id());
        ps.setString(2, track.title());
        ps.setString(3, track.artist());
        ps.setLong(4, track.durationSeconds());
        ps.setString(5, track.sourceUrl());
        ps.setLong(6, 10_000L);
        ps.executeUpdate();
      }

      cache.touchUsageAsync(track.id()).get(5, TimeUnit.SECONDS);

      try (Connection conn = cache.getConnection();
          PreparedStatement ps =
              conn.prepareStatement("SELECT last_used FROM tracks WHERE id = ?")) {
        ps.setString(1, track.id());
        try (ResultSet rs = ps.executeQuery()) {
          assertTrue(rs.next());
          assertTrue(rs.getLong("last_used") > 10_000L);
        }
      }
      assertTrue(Files.getLastModifiedTime(audioFile).toMillis() > initialMtimeMs);

      try (Connection conn = cache.getConnection();
          PreparedStatement ps =
              conn.prepareStatement("UPDATE tracks SET last_used = ? WHERE id = ?")) {
        ps.setLong(1, 5_000L);
        ps.setString(2, track.id());
        ps.executeUpdate();
      }

      cache.touchAudioUsage(track.id());
      cache.touchUsageAsync(track.id()).get(5, TimeUnit.SECONDS);

      try (Connection conn = cache.getConnection();
          PreparedStatement ps =
              conn.prepareStatement("SELECT last_used FROM tracks WHERE id = ?")) {
        ps.setString(1, track.id());
        try (ResultSet rs = ps.executeQuery()) {
          assertTrue(rs.next());
          assertEquals(5_000L, rs.getLong("last_used"));
        }
      }
    }
  }

  @Test
  void validateCacheReconcilesOrphanFilesAndMissingAudioFiles(@TempDir Path tempDir)
      throws Exception {
    VibesInDevPlugin plugin = mockPlugin(tempDir, 20.0);
    Track present = new Track("trk_present", "Present", "Artist", 120, "https://youtu.be/p");
    Track missingAudio = new Track("trk_missing", "Missing", "Artist", 120, "https://youtu.be/m");

    try (TrackCache cache = new TrackCache(plugin)) {
      Files.write(cache.audio(present.id()), new byte[] {1, 2, 3});
      cache.writeMetadata(present);

      Files.write(cache.audio(missingAudio.id()), new byte[] {1, 2, 3});
      cache.writeMetadata(missingAudio);

      Files.deleteIfExists(cache.audio(missingAudio.id()));
      Path orphanFile = cache.audio("trk_orphan");
      Files.write(orphanFile, new byte[] {4, 5, 6});

      cache.validateCache();

      assertTrue(Files.exists(cache.audio(present.id())));
      assertNotNull(cache.readMetadata(present.id()));
      assertNull(cache.readMetadata(missingAudio.id()));
      assertFalse(Files.exists(orphanFile));
    }
  }

  @Test
  void rejectUnsafeRawDirectoryBeforeDeletingAnything(@TempDir Path dir) throws Exception {
    Path sentinel = Files.writeString(dir.resolve("keep.txt"), "important");
    for (String raw : List.of("", ".", "..", "audio", "audio/parts", dir.toString())) {
      VibesInDevPlugin plugin = mockPlugin(dir, 20);
      when(plugin.getConfig().getString("cache.raw-directory", "raw")).thenReturn(raw);
      assertThrows(IllegalArgumentException.class, () -> new TrackCache(plugin), raw);
      assertTrue(Files.exists(sentinel));
    }
  }

  @Test
  void ignoreMalformedOrphanNamesAndPreserveSelfTitledTracks(@TempDir Path dir) throws Exception {
    var plugin = mockPlugin(dir, 20);
    try (TrackCache cache = new TrackCache(plugin)) {
      Track t = new Track("valid", "Band", "Band", 200, "spotify-lazy:Band");
      Files.write(cache.audio(t.id()), new byte[] {1});
      cache.writeMetadata(t);
      for (String name : List.of(".ogg", "..ogg", "...ogg")) {
        Files.write(cache.audioDirectory().resolve(name), new byte[] {1});
      }
      cache.validateCache();
      assertTrue(cache.hasAudio(t.id()));
    }
  }

  @Test
  void historyDistinguishesLikesSkipsStopsAndCompletedPlays(@TempDir Path dir) throws Exception {
    UUID player = UUID.randomUUID();
    Track seed = new Track("seed", "Song", "Seed", 160, "url");
    Track skipped = new Track("skip", "Skipped", "Other", 200, "url");
    Track stopped = new Track("stop", "Stopped", "Third", 120, "url");
    try (TrackCache cache = new TrackCache(mockPlugin(dir, 20))) {
      cache.persistHistory(player, seed);
      cache.persistHistory(player, skipped, Outcome.SKIPPED_EARLY);
      cache.persistHistory(player, stopped, Outcome.MANUAL_STOP);
      assertEquals(3, cache.loadHistory(player).size());
      assertEquals(List.of(seed), cache.getTopPlayedTracksForPlayer(player, 10, 60_000));
      assertEquals(List.of(seed), cache.getTrendingTracks(10));
      assertTrue(cache.getCoPlayedArtists(seed.artist(), 5).isEmpty());
      cache.recordTrackLiked(player, seed.id(), true);
      cache.persistHistory(player, seed);
      cache.recordTrackLiked(player, seed.id(), false);
      assertFalse(cache.isTrackLiked(player, seed.id()));
      cache.saveTrackFeatures(seed.id(), -12.0, 3.0, 125.0, null);
      cache.saveTrackFeatures(seed.id(), null, null, null, 0.7);
      assertEquals(125.0, cache.getTrackFeatures(seed.id()).bpm());
      assertEquals(0.7, cache.getTrackFeatures(seed.id()).energy());
    }
  }

  @Test
  void sharedListenersOutweighOnePersonsRepeatedPlays(@TempDir Path dir) {
    Track seed = new Track("seed", "Song", "Seed", 160, "url");
    Track repeated = new Track("repeat", "Repeat", "Repeat", 200, "url");
    Track shared = new Track("shared", "Shared", "Shared", 120, "url");
    try (TrackCache cache = new TrackCache(mockPlugin(dir, 20))) {
      for (int listener = 0; listener < 3; listener++) {
        UUID id = UUID.randomUUID();
        cache.persistHistory(id, seed);
        if (listener == 0) {
          for (int i = 0; i < 12; i++) cache.persistHistory(id, repeated);
        } else cache.persistHistory(id, shared);
      }
      assertEquals("shared", cache.getCoPlayedArtists("Seed", 2).getFirst());
    }
  }

  @Test
  void migratesLegacyMeasurementsAndPreservesActivityOnPartialUpdates(@TempDir Path dir)
      throws Exception {
    Path db = Files.createDirectories(dir.resolve("cache")).resolve("metadata.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE track_features (track_id TEXT PRIMARY KEY, loudness REAL, "
          + "dynamic_range REAL, bpm REAL, energy REAL, computed_at INTEGER)");
      stmt.execute("INSERT INTO track_features VALUES ('old', -12, 4, 90, 0.7, 1)");
    }
    try (TrackCache cache = new TrackCache(mockPlugin(dir, 20))) {
      assertNull(cache.getTrackFeatures("old").activity());
      cache.saveTrackFeatures("old", null, null, null, null, 0.3);
      cache.saveTrackFeatures("old", null, null, null, 0.6);
      var features = cache.getTrackFeaturesBatch(List.of("old")).get("old");
      assertEquals(0.3, features.activity());
      assertEquals(90, features.bpm());
      assertEquals(0.6, features.energy());
    }
  }
}
