package dev.redbeastsam.vibesindev.cache;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.recommendation.RecommendationManager.Outcome;
import dev.redbeastsam.vibesindev.recommendation.PlayerTasteProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.stream.Stream;

public final class TrackCache implements AutoCloseable {
  public record TasteProfileSnapshot(
      Map<String, Double> affinities,
      Map<String, Double> genres,
      Map<String, Long> dislikes,
      Map<String, Set<String>> lineage,
      long lastSync,
      Map<String, Double> playGenreMass,
      Map<String, Double> spotifyGenreMass,
      Map<String, Long> affinityTimestamps,
      Double exploreRatio,
      Map<String, Map<String, Double>> lineageWeights) {
    public TasteProfileSnapshot(Map<String, Double> affinities, Map<String, Double> genres,
        Map<String, Long> dislikes, Map<String, Set<String>> lineage, long lastSync,
        Map<String, Double> playGenreMass, Map<String, Double> spotifyGenreMass,
        Map<String, Long> affinityTimestamps, Double exploreRatio) {
      this(affinities, genres, dislikes, lineage, lastSync, playGenreMass, spotifyGenreMass,
          affinityTimestamps, exploreRatio, Map.of());
    }
  }

  private static final String[] SCHEMA_DDL = {
    "PRAGMA journal_mode = WAL;",
    "PRAGMA synchronous = NORMAL;",
    "CREATE TABLE IF NOT EXISTS tracks ("
        + "id TEXT PRIMARY KEY, "
        + "title TEXT, "
        + "artist TEXT, "
        + "duration INTEGER, "
        + "source TEXT, "
        + "last_used INTEGER)",
    "CREATE TABLE IF NOT EXISTS player_history ("
        + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, "
        + "player_uuid TEXT NOT NULL, "
        + "track_id TEXT NOT NULL, "
        + "played_at INTEGER NOT NULL, "
        + "liked INTEGER DEFAULT 0, "
        + "skipped INTEGER DEFAULT 0)",
    "CREATE INDEX IF NOT EXISTS idx_player_history_uuid ON player_history(player_uuid, played_at DESC)",
    "CREATE TABLE IF NOT EXISTS player_taste_profiles ("
        + "player_uuid TEXT PRIMARY KEY, "
        + "affinities_json TEXT, "
        + "genres_json TEXT, "
        + "dislikes_json TEXT, "
        + "lineage_json TEXT, "
        + "last_sync INTEGER, "
        + "genre_mass_json TEXT, "
        + "affinity_ts_json TEXT)",
    "CREATE TABLE IF NOT EXISTS artist_genres ("
        + "artist_norm TEXT PRIMARY KEY, "
        + "genres_json TEXT NOT NULL, "
        + "source TEXT NOT NULL, "
        + "fetched_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS track_features ("
        + "track_id TEXT PRIMARY KEY, "
        + "loudness REAL, "
        + "dynamic_range REAL, "
        + "bpm REAL, "
        + "energy REAL, "
        + "activity REAL, "
        + "computed_at INTEGER)",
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
        + "outcome TEXT)",
    "CREATE INDEX IF NOT EXISTS idx_rec_impr_player_ts ON rec_impressions(player_uuid, ts);",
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
        + "PRIMARY KEY (impression_id, track_id))",
    "CREATE TABLE IF NOT EXISTS player_spotify_tracks ("
        + "player_uuid TEXT NOT NULL, "
        + "track_id TEXT NOT NULL, "
        + "source TEXT NOT NULL, "
        + "title TEXT NOT NULL, "
        + "artist TEXT NOT NULL, "
        + "duration_s INTEGER NOT NULL, "
        + "added_at INTEGER, "
        + "synced_at INTEGER NOT NULL, "
        + "PRIMARY KEY (player_uuid, track_id, source))",
    "CREATE INDEX IF NOT EXISTS idx_pst_player_uuid ON player_spotify_tracks(player_uuid);",
    "CREATE TABLE IF NOT EXISTS artist_relations ("
        + "a_norm TEXT NOT NULL, "
        + "b_norm TEXT NOT NULL, "
        + "kind TEXT NOT NULL, "
        + "weight REAL NOT NULL, "
        + "source TEXT NOT NULL, "
        + "fetched_at INTEGER NOT NULL, "
        + "PRIMARY KEY (a_norm, b_norm))",
    "CREATE INDEX IF NOT EXISTS idx_artist_relations_a ON artist_relations(a_norm);",
    "CREATE INDEX IF NOT EXISTS idx_artist_relations_b ON artist_relations(b_norm);"
  };

  private static final String[] MIGRATION_ALTERS = {
    "ALTER TABLE track_features ADD COLUMN activity REAL",
    "ALTER TABLE player_history ADD COLUMN liked INTEGER DEFAULT 0;",
    "ALTER TABLE player_history ADD COLUMN skipped INTEGER DEFAULT 0;",
    "ALTER TABLE player_taste_profiles ADD COLUMN genre_mass_json TEXT",
    "ALTER TABLE player_taste_profiles ADD COLUMN affinity_ts_json TEXT",
    "ALTER TABLE player_taste_profiles ADD COLUMN explore_ratio REAL DEFAULT 0.20"
  };

  private final Path root;
  private final Path audio;
  private final Path raw;
  private final VibesInDevPlugin plugin;
  private final SqliteConnectionPool pool;
  private final RecommendationDao recommendationDao;
  private static final long CLEANUP_COOLDOWN_MS = 5 * 60 * 1000L;
  private static final long TOUCH_THROTTLE_MS = 60_000L;
  private final Object cleanupLock = new Object();
  private final ConcurrentHashMap<String, Long> lastTouchAt = new ConcurrentHashMap<>();
  private final AsyncTaskTracker asyncTasks;
  private volatile boolean shuttingDown = false;
  private long lastCleanupCheck = 0;

  public TrackCache(VibesInDevPlugin plugin) {
    this.plugin = plugin;

    root = plugin.getDataFolder().toPath()
        .resolve(plugin.getConfig().getString("cache.directory", "cache")).toAbsolutePath().normalize();
    audio = root.resolve("audio");
    raw = root.resolve(plugin.getConfig().getString("cache.raw-directory", "raw")).normalize();
    // Startup cleanup must never target the database, the audio cache or an external directory.
    if (raw.equals(root) || !raw.startsWith(root) || raw.startsWith(audio)) {
      throw new IllegalArgumentException("cache.raw-directory must be a separate cache subdirectory");
    }
    try {
      Files.createDirectories(root);
      for (Path dir : List.of(audio, raw)) {
        Path current = root;
        for (Path part : root.relativize(dir)) {
          current = current.resolve(part);
          if (Files.isSymbolicLink(current)) {
            throw new IllegalArgumentException("Cache subdirectory cannot be a symlink: " + current);
          }
        }
        Files.createDirectories(dir);
      }
      if (Files.isSameFile(audio, raw)) throw new IllegalArgumentException("Overlapping cache directories");
    } catch (IOException e) {
      throw new RuntimeException("Could not create cache directories", e);
    }

    String dbUrl = "jdbc:sqlite:" + root.resolve("metadata.db").toAbsolutePath().toString();
    this.pool = new SqliteConnectionPool(dbUrl);
    this.recommendationDao = new RecommendationDao(pool, plugin.getLogger());
    this.asyncTasks = new AsyncTaskTracker(() -> shuttingDown || pool.isClosed());
    initDatabase();
    validateCache();
  }

  private void initDatabase() {
    try {
      Class.forName("org.sqlite.JDBC");
    } catch (ClassNotFoundException e) {
      logWarning("SQLite JDBC driver not found! Metadata cache might fail.");
    }

    try (Connection conn = getConnection();
        Statement stmt = conn.createStatement()) {
      for (String sql : SCHEMA_DDL) {
        stmt.execute(sql);
      }
      addColumnsIfMissing(stmt);
    } catch (SQLException e) {
      plugin.getLogger().severe("Could not initialize TrackCache database: " + e.getMessage());
      return;
    }

    try (Connection conn = getConnection()) {
      migratePlayerHistoryDropCascade(conn);
      try (Statement stmt = conn.createStatement()) {
        boolean hasOutcome = false;
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(player_history)")) {
          while (rs.next()) hasOutcome |= "outcome".equalsIgnoreCase(rs.getString("name"));
        }
        if (!hasOutcome) stmt.execute("ALTER TABLE player_history ADD COLUMN outcome TEXT");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_history_track ON player_history(track_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_impressions_ts ON rec_impressions(ts)");
      }
    } catch (SQLException e) {
      plugin.getLogger().severe("Could not migrate TrackCache database: " + e.getMessage());
    }
  }

  private static void addColumnsIfMissing(Statement stmt) {
    for (String sql : MIGRATION_ALTERS) {
      try {
        stmt.execute(sql);
      } catch (SQLException ignored) {
      }
    }
  }

  private void migratePlayerHistoryDropCascade(Connection conn) throws SQLException {
    String tableSql = null;
    try (Statement q = conn.createStatement();
        ResultSet rs =
            q.executeQuery(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'player_history'")) {
      if (rs.next()) {
        tableSql = rs.getString("sql");
      }
    }

    if (tableSql == null || !tableSql.toUpperCase(Locale.ROOT).contains("ON DELETE CASCADE")) {
      return;
    }

    // PRAGMA foreign_keys cannot be toggled inside a transaction in SQLite.
    try (Statement pragmaStmt = conn.createStatement()) {
      pragmaStmt.execute("PRAGMA foreign_keys = OFF;");
    }

    try {
      SqliteConnectionPool.inTransaction(
          conn,
          c -> {
            try (Statement s = c.createStatement()) {
              s.execute(
                  "CREATE TABLE player_history_new ("
                      + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, "
                      + "player_uuid TEXT NOT NULL, "
                      + "track_id TEXT NOT NULL, "
                      + "played_at INTEGER NOT NULL, "
                      + "liked INTEGER DEFAULT 0, "
                      + "skipped INTEGER DEFAULT 0)");
              s.execute(
                  "INSERT INTO player_history_new (row_id, player_uuid, track_id, played_at,"
                      + " liked, skipped) SELECT row_id, player_uuid, track_id, played_at,"
                      + " COALESCE(liked, 0), COALESCE(skipped, 0) FROM player_history");
              s.execute("DROP TABLE player_history");
              s.execute("ALTER TABLE player_history_new RENAME TO player_history");
              s.execute(
                  "CREATE INDEX IF NOT EXISTS idx_player_history_uuid ON player_history(player_uuid,"
                      + " played_at DESC)");
            }
          });
      logInfo("Migrated player_history table to remove ON DELETE CASCADE.");
    } finally {
      try (Statement pragmaStmt = conn.createStatement()) {
        pragmaStmt.execute("PRAGMA foreign_keys = ON;");
      }
    }
  }

  public Connection getConnection() throws SQLException {
    return pool.getConnection();
  }

  @Override
  public void close() {
    shutdown();
  }

  public void shutdown() {
    shuttingDown = true;
    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    asyncTasks.await(2_000L);
    long remainingMs =
        Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    recommendationDao.awaitPendingTasks(remainingMs);
    pool.shutdown();
  }

  private Logger logger() {
    return plugin != null ? plugin.getLogger() : null;
  }

  private void logInfo(String message) {
    Logger log = logger();
    if (log != null) {
      log.info(message);
    }
  }

  private void logWarning(String message) {
    SqliteConnectionPool.logWarning(logger(), message);
  }

  private int deleteMatchingFiles(Path dir, Predicate<Path> filter) throws IOException {
    if (!Files.isDirectory(dir)) {
      return 0;
    }
    int count = 0;
    try (Stream<Path> files = Files.list(dir)) {
      for (Path file : files.toList()) {
        if (Files.isRegularFile(file) && filter.test(file)) {
          Files.deleteIfExists(file);
          count++;
        }
      }
    }
    return count;
  }

  void validateCache() {
    logInfo("Validating cache database...");
    int cleaned = 0;

    // 1. Clear raw directory (failed/partial downloads)
    try {
      cleaned += deleteMatchingFiles(raw, p -> true);
    } catch (IOException e) {
      logWarning("Failed to clear raw directory: " + e.getMessage());
    }

    // 2. Validate audio and DB consistency
    try {
      Set<String> validIds = new HashSet<>();

      if (Files.isDirectory(audio)) {
        try (Stream<Path> audioFiles = Files.list(audio)) {
          for (Path audioFile : audioFiles.toList()) {
            if (!Files.isRegularFile(audioFile)) continue;

            String fileName = audioFile.getFileName().toString();
            if (!fileName.endsWith(".ogg")) continue;

            String id = fileName.substring(0, fileName.length() - 4);

            // Corrupt file detection
            if (Files.size(audioFile) == 0) {
              Files.deleteIfExists(audioFile);
              cleaned++;
              continue;
            }

            if (id.isBlank() || id.trim().equals(".") || id.trim().equals("..")) continue;
            if (id.equals(sanitizeFileId(id))) validIds.add(id);
          }
        }
      }

      // Sync database
      try (Connection conn = getConnection()) {
        // Delete tracks from DB that have no corresponding audio file
        Set<String> dbIds = new HashSet<>();
        try (Statement stmt = conn.createStatement();
            ResultSet rs = stmt.executeQuery("SELECT id FROM tracks")) {
          while (rs.next()) {
            dbIds.add(rs.getString("id"));
          }
        }

        try (PreparedStatement deleteStmt =
                conn.prepareStatement(
                    "DELETE FROM tracks WHERE id = ? AND NOT EXISTS (SELECT 1 FROM player_history"
                        + " WHERE track_id = tracks.id)");
            PreparedStatement clearLastUsedStmt =
                conn.prepareStatement(
                    "UPDATE tracks SET last_used = 0 WHERE id = ? AND last_used != 0")) {
          for (String dbId : dbIds) {
            if (!validIds.contains(dbId)) {
              deleteStmt.setString(1, dbId);
              deleteStmt.addBatch();
              clearLastUsedStmt.setString(1, dbId);
              clearLastUsedStmt.addBatch();
              cleaned++;
            }
          }
          deleteStmt.executeBatch();
          clearLastUsedStmt.executeBatch();
        }

        // Delete audio files that have no DB entry
        for (String validId : validIds) {
          if (!dbIds.contains(validId)) {
            Files.deleteIfExists(audio(validId));
            cleaned++;
          }
        }

      }
    } catch (IOException | SQLException e) {
      logWarning("Failed to validate audio cache: " + e.getMessage());
    }

    if (cleaned > 0) {
      logInfo("Cache validation complete. Cleaned " + cleaned + " invalid/partial files.");
    }

    cleanupOldTracks(null);
  }

  public Path audioDirectory() {
    return audio;
  }

  public Path rawDirectory() {
    return raw;
  }

  public static String sanitizeFileId(String id) {
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("Track id cannot be null or blank");
    }
    String trimmed = id.trim();
    if (trimmed.equals(".") || trimmed.equals("..")) {
      throw new IllegalArgumentException("Invalid track id: " + id);
    }
    String sanitized =
        id.replace("/", "_").replace("\\", "_").replace("%", "_").replace("\0", "");
    while (sanitized.contains("..")) {
      sanitized = sanitized.replace("..", "_");
    }
    if (sanitized.isBlank() || sanitized.equals(".")) {
      throw new IllegalArgumentException("Invalid track id: " + id);
    }
    return sanitized;
  }

  public Path audio(String id) {
    String safeId = sanitizeFileId(id);
    Path normalizedAudio = audio.normalize();
    Path resolved = normalizedAudio.resolve(safeId + ".ogg").normalize();
    if (!resolved.startsWith(normalizedAudio)) {
      throw new IllegalArgumentException("Track path escapes audio directory: " + id);
    }
    return resolved;
  }

  public boolean hasAudio(String id) {
    if (id == null || id.isBlank() || !plugin.getConfig().getBoolean("cache.enabled", true)) {
      return false;
    }

    Path file = audio(id);

    if (!Files.isRegularFile(file)) {
      return false;
    }

    try {
      if (Files.size(file) == 0) {
        Files.deleteIfExists(file);
        lastTouchAt.remove(id);
        scheduleZeroByteMetadataEviction(id);
        return false;
      }
    } catch (IOException e) {
      return false;
    }

    return true;
  }

  private void scheduleZeroByteMetadataEviction(String id) {
    asyncTasks.submit(
        () -> {
          try (Connection conn = getConnection()) {
            evictTrackMetadata(conn, id);
          } catch (SQLException ignored) {
          }
        });
  }

  /** Updates audio file mtime and SQLite {@code last_used} asynchronously, throttled per track. */
  public void touchAudioUsage(String id) {
    touchUsageAsync(id);
  }

  CompletableFuture<Void> touchUsageAsync(String id) {
    if (id == null || id.isBlank() || shuttingDown || pool.isClosed()) {
      return CompletableFuture.completedFuture(null);
    }
    long now = System.currentTimeMillis();
    AtomicBoolean shouldTouch = new AtomicBoolean(false);
    lastTouchAt.compute(
        id,
        (key, prev) -> {
          if (prev != null && (now - prev) < TOUCH_THROTTLE_MS) {
            return prev;
          }
          shouldTouch.set(true);
          return now;
        });
    if (!shouldTouch.get()) {
      return CompletableFuture.completedFuture(null);
    }

    return asyncTasks.submit(
        () -> {
          try {
            Path file = audio(id);
            if (Files.isRegularFile(file)) {
              Files.setLastModifiedTime(file, FileTime.fromMillis(now));
            }
          } catch (IOException | IllegalArgumentException ignored) {
          }

          if (shuttingDown || pool.isClosed()) {
            return;
          }
          pool.update(
              "UPDATE tracks SET last_used = ? WHERE id = ?",
              ps -> {
                ps.setLong(1, now);
                ps.setString(2, id);
              },
              null,
              null);
        });
  }

  public void writeMetadata(Track track) throws IOException {
    long now = System.currentTimeMillis();

    try (Connection conn = getConnection();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO tracks (id, title, artist, duration, source, last_used) VALUES (?, ?,"
                    + " ?, ?, ?, ?) ON CONFLICT(id) DO UPDATE SET title=excluded.title,"
                    + " artist=excluded.artist, duration=excluded.duration, source=excluded.source,"
                    + " last_used=excluded.last_used")) {
      ps.setString(1, track.id());
      ps.setString(2, track.title());
      ps.setString(3, track.artist());
      ps.setLong(4, track.durationSeconds());
      ps.setString(5, track.sourceUrl());
      ps.setLong(6, now);
      ps.executeUpdate();
    } catch (SQLException e) {
      throw new IOException("Failed to write metadata to database", e);
    }

    lastTouchAt.put(track.id(), now);

    Path audioFile = audio(track.id());
    if (Files.isRegularFile(audioFile)) {
      try {
        Files.setLastModifiedTime(audioFile, FileTime.fromMillis(now));
      } catch (IOException ignored) {
      }
    }

    asyncTasks.submit(() -> cleanupOldTracks(track.id()));
  }

  public void cleanupOldTracks(String protectedId) {
    if (shuttingDown
        || pool.isClosed()
        || !plugin.getConfig().getBoolean("cache.cleanup-enabled", true)) {
      return;
    }

    synchronized (cleanupLock) {
      if (shuttingDown || pool.isClosed()) {
        return;
      }
      long now = System.currentTimeMillis();
      if (protectedId != null && (now - lastCleanupCheck < CLEANUP_COOLDOWN_MS)) {
        return;
      }
      lastCleanupCheck = now;

      try {
        if (!Files.isDirectory(audio)) {
          return;
        }

        long totalSizeBytes = 0;
        try (Stream<Path> audioFiles = Files.list(audio)) {
          for (Path audioFile :
              audioFiles
                  .filter(Files::isRegularFile)
                  .filter(p -> p.getFileName().toString().endsWith(".ogg"))
                  .toList()) {
            totalSizeBytes += Files.size(audioFile);
          }
        }

        double maxGb = plugin.getConfig().getDouble("cache.max-size-gb", 20.0);
        long maxBytes = (long) (maxGb * 1024 * 1024 * 1024);

        if (totalSizeBytes <= maxBytes) {
          return;
        }

        try (Connection conn = getConnection();
            Statement stmt = conn.createStatement();
            ResultSet rs =
                stmt.executeQuery(
                    "SELECT id FROM tracks ORDER BY CASE WHEN last_used > 0 THEN 0 ELSE 1 END,"
                        + " last_used ASC")) {
          while (rs.next() && totalSizeBytes > maxBytes) {
            String id = rs.getString("id");

            if (id.equals(protectedId)) {
              continue;
            }

            Path audioFile = audio(id);
            if (Files.isRegularFile(audioFile)) {
              long size = Files.size(audioFile);
              Files.deleteIfExists(audioFile);
              totalSizeBytes -= size;
              logInfo("Removed old cached track to save space: " + id);
            }

            evictTrackMetadata(conn, id);
          }
        }
      } catch (IOException | SQLException e) {
        if (!shuttingDown && !pool.isClosed()) {
          logWarning("Could not clean music cache: " + e.getMessage());
        }
      }
    }
  }

  public void deleteRawFile(Path file) {
    if (file == null) {
      return;
    }
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      logWarning(
          "Could not delete temporary raw audio: "
              + file.getFileName().toString()
              + " — "
              + e.getMessage());
    }
  }

  // =======================================================
  // PLAYER HISTORY (persisted)
  // =======================================================

  /**
   * Persists one history entry. The in-memory deque is still the authority for the current session;
   * this just survives restarts.
   */
  public void persistHistory(java.util.UUID playerUuid, Track track) {
    persistHistory(playerUuid, track, Outcome.COMPLETED);
  }

  public void persistHistory(java.util.UUID playerUuid, Track track,
      Outcome outcome) {
    if (track == null || playerUuid == null) return;

    // Ensure the track exists in the tracks table first
    try {
      Track existing = readMetadata(track.id());
      if (existing == null) {
        writeMetadataSilent(track);
      } else {
        touchUsageAsync(track.id());
      }
    } catch (java.io.IOException ignored) {
    }

    int historyLimit = Math.max(0, plugin.getConfig().getInt("playback.history-limit", 50));

    try {
      pool.inTransaction(
          conn -> {
            // Insert the new row
            try (PreparedStatement ps =
                conn.prepareStatement(
                    "INSERT INTO player_history (player_uuid, track_id, played_at, skipped, outcome)"
                        + " VALUES (?, ?, ?, ?, ?)")) {
              ps.setString(1, playerUuid.toString());
              ps.setString(2, track.id());
              ps.setLong(3, System.currentTimeMillis());
              ps.setInt(4, outcome == Outcome.SKIPPED_EARLY || outcome == Outcome.SKIPPED_LATE ? 1 : 0);
              ps.setString(5, outcome.name());
              ps.executeUpdate();
            }

            // Trim to historyLimit (delete oldest beyond the cap)
            try (PreparedStatement ps =
                conn.prepareStatement(
                    "DELETE FROM player_history WHERE player_uuid = ? AND row_id NOT IN ("
                        + "  SELECT row_id FROM player_history WHERE player_uuid = ?"
                        + "  ORDER BY played_at DESC, row_id DESC LIMIT ?"
                        + ")")) {
              ps.setString(1, playerUuid.toString());
              ps.setString(2, playerUuid.toString());
              ps.setInt(3, historyLimit);
              ps.executeUpdate();
            }
          });
    } catch (SQLException e) {
      logWarning("[VibesInDev] Could not persist history: " + e.getMessage());
    }
  }

  /** Records or updates whether a player liked a track in their listening history. */
  public void recordTrackLiked(UUID playerUuid, String trackId, boolean liked) {
    if (playerUuid == null || trackId == null) return;
    String sql = liked
        ? "UPDATE player_history SET liked = ? WHERE row_id = (SELECT row_id FROM player_history"
            + " WHERE player_uuid = ? AND track_id = ? ORDER BY played_at DESC, row_id DESC LIMIT 1)"
        : "UPDATE player_history SET liked = ? WHERE player_uuid = ? AND track_id = ?";
    try (Connection conn = getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, liked ? 1 : 0);
      ps.setString(2, playerUuid.toString());
      ps.setString(3, trackId);
      int rows = ps.executeUpdate();
      if (rows == 0 && liked) {
        // Not found in recent history - insert fresh record
        try (PreparedStatement insertPs =
            conn.prepareStatement(
                "INSERT INTO player_history (player_uuid, track_id, played_at, liked, skipped, outcome)"
                    + " VALUES (?, ?, ?, 1, 0, 'LIKE_ONLY')")) {
          insertPs.setString(1, playerUuid.toString());
          insertPs.setString(2, trackId);
          insertPs.setLong(3, System.currentTimeMillis());
          insertPs.executeUpdate();
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Could not record track like: " + e.getMessage());
    }
  }

  /** Checks if a player has marked this track as liked. */
  public boolean isTrackLiked(UUID playerUuid, String trackId) {
    if (playerUuid == null || trackId == null) return false;
    String sql =
        "SELECT liked FROM player_history WHERE player_uuid = ? AND track_id = ? AND liked = 1"
            + " LIMIT 1";
    return pool.query(
        sql,
        ps -> {
          ps.setString(1, playerUuid.toString());
          ps.setString(2, trackId);
        },
        ResultSet::next,
        false,
        null,
        null);
  }

  public java.util.List<Track> loadHistory(java.util.UUID playerUuid) {
    String sql =
        "SELECT ph.track_id AS id, COALESCE(t.title, ph.track_id) AS title, COALESCE(t.artist,"
            + " 'Unknown') AS artist, COALESCE(t.duration, 0) AS duration, COALESCE(t.source,"
            + " '') AS source FROM player_history ph LEFT JOIN tracks t ON ph.track_id = t.id "
            + "WHERE ph.player_uuid = ? ORDER BY ph.played_at DESC";
    return pool.queryList(
        sql,
        ps -> ps.setString(1, playerUuid.toString()),
        SqliteConnectionPool::readTrack,
        logger(),
        "[VibesInDev] Could not load history");
  }

  /** Clears all persisted history for a player. */
  public void clearPlayerHistory(java.util.UUID playerUuid) {
    pool.update(
        "DELETE FROM player_history WHERE player_uuid = ?",
        ps -> ps.setString(1, playerUuid.toString()),
        logger(),
        "[VibesInDev] Could not clear history");
  }

  /** Write metadata without throwing - used when ensuring history track exists. */
  private void writeMetadataSilent(Track track) {
    try {
      writeMetadata(track);
    } catch (java.io.IOException ignored) {
    }
  }

  /**
   * Evicts cached metadata for a track only if it is not referenced by player_history; otherwise
   * marks last_used = 0 so history queries retaining JOINs to tracks stay intact.
   */
  private void evictTrackMetadata(Connection conn, String id) throws SQLException {
    lastTouchAt.remove(id);
    try (PreparedStatement ps =
        conn.prepareStatement(
            "DELETE FROM tracks WHERE id = ? AND NOT EXISTS (SELECT 1 FROM player_history WHERE"
                + " track_id = tracks.id)")) {
      ps.setString(1, id);
      if (ps.executeUpdate() == 0) {
        try (PreparedStatement upd =
            conn.prepareStatement("UPDATE tracks SET last_used = 0 WHERE id = ?")) {
          upd.setString(1, id);
          upd.executeUpdate();
        }
      }
    }
  }

  public void invalidate(String id) {
    if (id == null || id.isBlank()) return;
    lastTouchAt.remove(id);
    try {
      Files.deleteIfExists(audio(id));
      try (Connection conn = getConnection()) {
        evictTrackMetadata(conn, id);
      }
    } catch (Exception ignored) {
    }
  }

  public Track readMetadataQuietly(String id) {
    if (id == null || id.isBlank()) return null;
    try {
      return readMetadata(id);
    } catch (Exception ignored) {
      return null;
    }
  }

  public Track readMetadata(String id) throws IOException {
    try (Connection conn = getConnection();
        PreparedStatement ps = conn.prepareStatement("SELECT * FROM tracks WHERE id = ?")) {
      ps.setString(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return SqliteConnectionPool.readTrack(rs);
        }
      }
    } catch (SQLException e) {
      throw new IOException("Failed to read metadata from database", e);
    }
    return null;
  }

  // =======================================================
  // RECOMMENDATION & COLLABORATIVE FILTERING QUERIES
  // =======================================================

  /** Returns the player's most listened artists with play counts from SQLite history. */
  public Map<String, Integer> getTopArtistsForPlayer(UUID playerUuid, int limit) {
    return recommendationDao.getTopArtistsForPlayer(playerUuid, limit);
  }

  /** Collaborative filtering query: "Players who played Artist X also played Artist Y". */
  public List<String> getCoPlayedArtists(String seedArtist, int limit) {
    return recommendationDao.getCoPlayedArtists(seedArtist, limit);
  }

  /** Surfaces cached tracks by a given artist. */
  public List<Track> getTracksByArtist(String artist, int limit) {
    return recommendationDao.getTracksByArtist(artist, limit);
  }

  /** Surfaces the most popular tracks across the entire server. */
  public List<Track> getTrendingTracks(int limit) {
    return recommendationDao.getTrendingTracks(limit);
  }

  public record TrackFeatures(
      Double loudness, Double dynamicRange, Double bpm, Double energy, Double activity, long computedAt) {
    public TrackFeatures(Double loudness, Double dynamicRange, Double bpm, Double energy, long computedAt) {
      this(loudness, dynamicRange, bpm, energy, null, computedAt);
    }
  }

  public void saveTrackFeatures(
      String trackId, Double loudness, Double dynamicRange, Double bpm, Double energy) {
    saveTrackFeatures(trackId, loudness, dynamicRange, bpm, energy, null);
  }

  public void saveTrackFeatures(String trackId, Double loudness, Double dynamicRange,
      Double bpm, Double energy, Double activity) {
    recommendationDao.saveTrackFeatures(trackId, loudness, dynamicRange, bpm, energy, activity);
  }

  public TrackFeatures getTrackFeatures(String trackId) {
    return recommendationDao.getTrackFeatures(trackId);
  }

  public Map<String, TrackFeatures> getTrackFeaturesBatch(Collection<String> trackIds) {
    return recommendationDao.getTrackFeaturesBatch(trackIds);
  }

  // =======================================================
  // TASTE PROFILE PERSISTENCE
  // =======================================================

  public void saveTasteProfile(
      UUID playerUuid,
      String affinitiesJson,
      String genresJson,
      String dislikesJson,
      String lineageJson,
      long lastSync,
      String genreMassJson,
      String affinityTsJson,
      double exploreRatio) {
    recommendationDao.saveTasteProfile(
        playerUuid,
        affinitiesJson,
        genresJson,
        dislikesJson,
        lineageJson,
        lastSync,
        genreMassJson,
        affinityTsJson,
        exploreRatio);
  }

  public void saveTasteProfile(
      UUID playerUuid,
      String affinitiesJson,
      String genresJson,
      String dislikesJson,
      String lineageJson,
      long lastSync,
      String genreMassJson,
      String affinityTsJson) {
    recommendationDao.saveTasteProfile(
        playerUuid,
        affinitiesJson,
        genresJson,
        dislikesJson,
        lineageJson,
        lastSync,
        genreMassJson,
        affinityTsJson,
        0.20);
  }

  public TasteProfileSnapshot loadTasteProfile(UUID playerUuid) {
    return recommendationDao.loadTasteProfile(playerUuid);
  }

  public List<PlayerTasteProfile.FatigueEntry> getRecentFatigueHistory(
      UUID playerUuid, int limit, long maxAgeMs) {
    return recommendationDao.getRecentFatigueHistory(playerUuid, limit, maxAgeMs);
  }

  // =======================================================
  // ARTIST GENRE CACHE (Phase 2.1)
  // =======================================================

  public record CachedArtistGenres(List<String> genres, String source, long fetchedAt) {}

  public CachedArtistGenres getCachedArtistGenres(String artistNorm) {
    return recommendationDao.getCachedArtistGenres(artistNorm);
  }

  public void saveArtistGenres(String artistNorm, List<String> genres, String source) {
    recommendationDao.saveArtistGenres(artistNorm, genres, source);
  }

  // =======================================================
  // ARTIST RELATIONS / DATA-DRIVEN LINEAGE (Phase 4.1)
  // =======================================================

  public record ArtistRelation(
      String aNorm, String bNorm, String kind, double weight, String source, long fetchedAt) {}

  public void saveArtistRelation(
      String aNorm, String bNorm, String kind, double weight, String source) {
    recommendationDao.saveArtistRelation(aNorm, bNorm, kind, weight, source);
  }

  public void saveArtistRelations(List<ArtistRelation> relations) {
    recommendationDao.saveArtistRelations(relations);
  }

  public Map<String, Double> getArtistRelations(String artistNorm) {
    return recommendationDao.getArtistRelations(artistNorm);
  }

  public List<ArtistRelation> getAllArtistRelations() {
    return recommendationDao.getAllArtistRelations();
  }

  // =======================================================
  // RECOMMENDATION TELEMETRY (Phase 0 / Phase 5.1)
  // =======================================================

  public record CandidateTelemetry(
      String trackId,
      int rank,
      String source,
      double score,
      double heuristicScore,
      Double learnedScore,
      double selectionProbability,
      boolean selected,
      String featuresJson) {}

  public void logRecImpression(
      String impressionId,
      long ts,
      UUID playerUuid,
      UUID partyUuid,
      String seedTrackId,
      String engineVersion,
      String modelVersion,
      String requestedMode,
      String effectiveMode,
      double modeProbability,
      String modeFallbacksJson,
      int relaxationLevel,
      int rawCandidates,
      int eligibleCandidates,
      String rejectionCountsJson,
      String providerStatusJson,
      long latencyMs,
      String selectedTrackId,
      List<CandidateTelemetry> candidates) {
    recommendationDao.logRecImpression(
        impressionId,
        ts,
        playerUuid,
        partyUuid,
        seedTrackId,
        engineVersion,
        modelVersion,
        requestedMode,
        effectiveMode,
        modeProbability,
        modeFallbacksJson,
        relaxationLevel,
        rawCandidates,
        eligibleCandidates,
        rejectionCountsJson,
        providerStatusJson,
        latencyMs,
        selectedTrackId,
        candidates);
  }

  public void updateRecImpressionOutcome(String impressionId, double completion, String outcome) {
    recommendationDao.updateRecImpressionOutcome(impressionId, completion, outcome);
  }

  public void pruneRecTelemetry(int retentionDays) {
    recommendationDao.pruneRecTelemetry(retentionDays);
  }

  public record TelemetryStats(
      int totalImpressions,
      int v2Count,
      int v1Count,
      int soloCount,
      int partyCount,
      int totalOutcomes,
      int completedCount,
      int earlySkipCount,
      int lateSkipCount,
      double completionRate,
      double earlySkipRate,
      long p50LatencyMs,
      long p95LatencyMs,
      Map<String, Integer> modeCounts,
      Map<String, Integer> sourceCounts,
      Map<String, Integer> relaxationLevels) {}

  public record TrainingSample(
      String featuresJson, double selectionProbability, double completion, String outcome) {}

  public List<TrainingSample> getLabeledTrainingSamples(int windowDays, int limit) {
    return recommendationDao.getLabeledTrainingSamples(windowDays, limit);
  }

  public TelemetryStats getRecommendationStats(int lastDays) {
    return recommendationDao.getRecommendationStats(lastDays);
  }

  public void savePlayerSpotifyTracks(UUID playerUuid, String source, List<Track> tracks) {
    recommendationDao.savePlayerSpotifyTracks(playerUuid, source, tracks);
  }

  public List<Track> getPlayerSpotifyTracks(UUID playerUuid, int limit) {
    return recommendationDao.getPlayerSpotifyTracks(playerUuid, limit);
  }

  public List<Track> getLikedTracksForPlayer(UUID playerUuid, int limit) {
    return recommendationDao.getLikedTracksForPlayer(playerUuid, limit);
  }

  public List<Track> getTopPlayedTracksForPlayer(UUID playerUuid, int limit, long maxAgeMs) {
    return recommendationDao.getTopPlayedTracksForPlayer(playerUuid, limit, maxAgeMs);
  }
}
