package dev.redbeastsam.vibesindev.cache;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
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
      Double exploreRatio) {
    public TasteProfileSnapshot(
        Map<String, Double> affinities,
        Map<String, Double> genres,
        Map<String, Long> dislikes,
        Map<String, Set<String>> lineage,
        long lastSync,
        Map<String, Double> playGenreMass,
        Map<String, Double> spotifyGenreMass,
        Map<String, Long> affinityTimestamps) {
      this(
          affinities,
          genres,
          dislikes,
          lineage,
          lastSync,
          playGenreMass,
          spotifyGenreMass,
          affinityTimestamps,
          0.20);
    }

    public TasteProfileSnapshot(
        Map<String, Double> affinities,
        Map<String, Double> genres,
        Map<String, Long> dislikes,
        Map<String, Set<String>> lineage,
        long lastSync,
        Map<String, Double> playGenreMass,
        Map<String, Double> spotifyGenreMass) {
      this(
          affinities,
          genres,
          dislikes,
          lineage,
          lastSync,
          playGenreMass,
          spotifyGenreMass,
          null,
          0.20);
    }

    public TasteProfileSnapshot(
        Map<String, Double> affinities,
        Map<String, Double> genres,
        Map<String, Long> dislikes,
        Map<String, Set<String>> lineage,
        long lastSync) {
      this(affinities, genres, dislikes, lineage, lastSync, null, null, null, 0.20);
    }
  }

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
  private final Set<CompletableFuture<?>> pendingAsyncTasks = ConcurrentHashMap.newKeySet();
  private volatile boolean shuttingDown = false;
  private long lastCleanupCheck = 0;

  public TrackCache(VibesInDevPlugin plugin) {
    this.plugin = plugin;

    root =
        plugin
            .getDataFolder()
            .toPath()
            .resolve(plugin.getConfig().getString("cache.directory", "cache"));

    audio = root.resolve("audio");
    raw = root.resolve(plugin.getConfig().getString("cache.raw-directory", "raw"));

    try {
      Files.createDirectories(audio);
      Files.createDirectories(raw);
    } catch (IOException e) {
      throw new RuntimeException("Could not create cache directories", e);
    }

    String dbUrl = "jdbc:sqlite:" + root.resolve("metadata.db").toAbsolutePath().toString();
    this.pool = new SqliteConnectionPool(dbUrl);
    this.recommendationDao = new RecommendationDao(pool, plugin.getLogger());
    initDatabase();
    validateCache();
  }

  private void initDatabase() {
    try {
      Class.forName("org.sqlite.JDBC");
    } catch (ClassNotFoundException e) {
      plugin.getLogger().warning("SQLite JDBC driver not found! Metadata cache might fail.");
    }

    try (Connection conn = getConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA journal_mode = WAL;");
      stmt.execute("PRAGMA synchronous = NORMAL;");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS tracks ("
              + "id TEXT PRIMARY KEY, "
              + "title TEXT, "
              + "artist TEXT, "
              + "duration INTEGER, "
              + "source TEXT, "
              + "last_used INTEGER"
              + ")");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS player_history ("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "player_uuid TEXT NOT NULL, "
              + "track_id TEXT NOT NULL, "
              + "played_at INTEGER NOT NULL, "
              + "liked INTEGER DEFAULT 0, "
              + "skipped INTEGER DEFAULT 0"
              + ")");
      // Schema migrations for pre-existing tables
      try {
        stmt.execute("ALTER TABLE player_history ADD COLUMN liked INTEGER DEFAULT 0;");
      } catch (SQLException ignored) {
      }
      try {
        stmt.execute("ALTER TABLE player_history ADD COLUMN skipped INTEGER DEFAULT 0;");
      } catch (SQLException ignored) {
      }
      stmt.execute(
          "CREATE INDEX IF NOT EXISTS idx_player_history_uuid ON player_history(player_uuid,"
              + " played_at DESC)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS player_taste_profiles ("
              + "player_uuid TEXT PRIMARY KEY, "
              + "affinities_json TEXT, "
              + "genres_json TEXT, "
              + "dislikes_json TEXT, "
              + "lineage_json TEXT, "
              + "last_sync INTEGER, "
              + "genre_mass_json TEXT, "
              + "affinity_ts_json TEXT"
              + ")");
      try {
        stmt.execute("ALTER TABLE player_taste_profiles ADD COLUMN genre_mass_json TEXT");
      } catch (SQLException ignored) {
        // Column already exists
      }
      try {
        stmt.execute("ALTER TABLE player_taste_profiles ADD COLUMN affinity_ts_json TEXT");
      } catch (SQLException ignored) {
        // Column already exists
      }
      try {
        stmt.execute(
            "ALTER TABLE player_taste_profiles ADD COLUMN explore_ratio REAL DEFAULT 0.20");
      } catch (SQLException ignored) {
        // Column already exists
      }
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS artist_genres ("
              + "artist_norm TEXT PRIMARY KEY, "
              + "genres_json TEXT NOT NULL, "
              + "source TEXT NOT NULL, "
              + "fetched_at INTEGER NOT NULL"
              + ")");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS track_features ("
              + "track_id TEXT PRIMARY KEY, "
              + "loudness REAL, "
              + "dynamic_range REAL, "
              + "bpm REAL, "
              + "energy REAL, "
              + "computed_at INTEGER"
              + ")");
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
              + "outcome TEXT"
              + ")");
      stmt.execute(
          "CREATE INDEX IF NOT EXISTS idx_rec_impr_player_ts ON rec_impressions(player_uuid, ts);");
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
              + "PRIMARY KEY (impression_id, track_id)"
              + ")");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS player_spotify_tracks ("
              + "player_uuid TEXT NOT NULL, "
              + "track_id TEXT NOT NULL, "
              + "source TEXT NOT NULL, "
              + "title TEXT NOT NULL, "
              + "artist TEXT NOT NULL, "
              + "duration_s INTEGER NOT NULL, "
              + "added_at INTEGER, "
              + "synced_at INTEGER NOT NULL, "
              + "PRIMARY KEY (player_uuid, track_id, source)"
              + ")");
      stmt.execute(
          "CREATE INDEX IF NOT EXISTS idx_pst_player_uuid ON player_spotify_tracks(player_uuid);");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS artist_relations ("
              + "a_norm TEXT NOT NULL, "
              + "b_norm TEXT NOT NULL, "
              + "kind TEXT NOT NULL, "
              + "weight REAL NOT NULL, "
              + "source TEXT NOT NULL, "
              + "fetched_at INTEGER NOT NULL, "
              + "PRIMARY KEY (a_norm, b_norm)"
              + ")");
      stmt.execute(
          "CREATE INDEX IF NOT EXISTS idx_artist_relations_a ON artist_relations(a_norm);");
      stmt.execute(
          "CREATE INDEX IF NOT EXISTS idx_artist_relations_b ON artist_relations(b_norm);");
    } catch (SQLException e) {
      plugin.getLogger().severe("Could not initialize TrackCache database: " + e.getMessage());
      return;
    }

    try (Connection conn = getConnection()) {
      migratePlayerHistoryDropCascade(conn);
    } catch (SQLException e) {
      plugin.getLogger().severe("Could not migrate TrackCache database: " + e.getMessage());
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

    conn.setAutoCommit(false);
    try (Statement s = conn.createStatement()) {
      s.execute(
          "CREATE TABLE player_history_new ("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "player_uuid TEXT NOT NULL, "
              + "track_id TEXT NOT NULL, "
              + "played_at INTEGER NOT NULL, "
              + "liked INTEGER DEFAULT 0, "
              + "skipped INTEGER DEFAULT 0"
              + ")");
      s.execute(
          "INSERT INTO player_history_new (row_id, player_uuid, track_id, played_at, liked,"
              + " skipped) SELECT row_id, player_uuid, track_id, played_at, COALESCE(liked, 0),"
              + " COALESCE(skipped, 0) FROM player_history");
      s.execute("DROP TABLE player_history");
      s.execute("ALTER TABLE player_history_new RENAME TO player_history");
      s.execute(
          "CREATE INDEX IF NOT EXISTS idx_player_history_uuid ON player_history(player_uuid,"
              + " played_at DESC)");
      conn.commit();
      logInfo("Migrated player_history table to remove ON DELETE CASCADE.");
    } catch (SQLException e) {
      conn.rollback();
      throw e;
    } finally {
      conn.setAutoCommit(true);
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
    awaitFutures(pendingAsyncTasks, 2_000L);
    long remainingMs =
        Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    recommendationDao.awaitPendingTasks(remainingMs);
    pool.shutdown();
  }

  private CompletableFuture<Void> trackAsyncTask(Runnable task) {
    if (shuttingDown || pool.isClosed()) {
      return CompletableFuture.completedFuture(null);
    }
    CompletableFuture<Void> future =
        CompletableFuture.runAsync(
            () -> {
              if (shuttingDown || pool.isClosed()) {
                return;
              }
              task.run();
            });
    pendingAsyncTasks.add(future);
    future.whenComplete((ignored, error) -> pendingAsyncTasks.remove(future));
    return future;
  }

  private static void awaitFutures(Set<CompletableFuture<?>> futures, long timeoutMs) {
    if (futures.isEmpty() || timeoutMs <= 0) {
      return;
    }
    CompletableFuture<?>[] snapshot = futures.toArray(new CompletableFuture<?>[0]);
    if (snapshot.length == 0) {
      return;
    }
    try {
      CompletableFuture.allOf(snapshot).get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException ignored) {
    }
  }

  private void logInfo(String message) {
    if (plugin != null && plugin.getLogger() != null) {
      plugin.getLogger().info(message);
    }
  }

  private void logWarning(String message) {
    if (plugin != null && plugin.getLogger() != null) {
      plugin.getLogger().warning(message);
    }
  }

  void validateCache() {
    logInfo("Validating cache database...");
    int cleaned = 0;

    // 1. Clear raw directory (failed/partial downloads)
    try {
      if (Files.isDirectory(raw)) {
        try (Stream<Path> rawFiles = Files.list(raw)) {
          for (Path rawFile : rawFiles.toList()) {
            if (Files.isRegularFile(rawFile)) {
              Files.deleteIfExists(rawFile);
              cleaned++;
            }
          }
        }
      }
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

            validIds.add(id);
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

        // Purge corrupted tracks where title = artist from older Spotify regex bugs
        try (Statement stmt = conn.createStatement();
            ResultSet rs =
                stmt.executeQuery(
                    "SELECT id FROM tracks WHERE LOWER(TRIM(title)) = LOWER(TRIM(artist)) AND"
                        + " (source LIKE '%spotify%' OR source LIKE 'spotify%')")) {
          List<String> corruptIds = new ArrayList<>();
          while (rs.next()) {
            corruptIds.add(rs.getString("id"));
          }
          for (String cId : corruptIds) {
            Files.deleteIfExists(audio(cId));
            evictTrackMetadata(conn, cId);
            cleaned++;
          }
          if (!corruptIds.isEmpty()) {
            logInfo(
                "Purged " + corruptIds.size() + " corrupted/stale Spotify cache entries.");
          }
        }
      }

      // Clean up old .properties files if migrating
      if (Files.isDirectory(root)) {
        try (Stream<Path> oldFiles = Files.list(root)) {
          for (Path oldFile : oldFiles.toList()) {
            if (Files.isRegularFile(oldFile)
                && oldFile.getFileName().toString().endsWith(".properties")) {
              Files.deleteIfExists(oldFile);
              cleaned++;
            }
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
    trackAsyncTask(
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

    return trackAsyncTask(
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
          try (Connection conn = getConnection();
              PreparedStatement ps =
                  conn.prepareStatement("UPDATE tracks SET last_used = ? WHERE id = ?")) {
            ps.setLong(1, now);
            ps.setString(2, id);
            ps.executeUpdate();
          } catch (SQLException ignored) {
          }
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

    trackAsyncTask(() -> cleanupOldTracks(track.id()));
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

    int historyLimit = plugin.getConfig().getInt("playback.history-limit", 50);

    try (Connection conn = getConnection()) {
      conn.setAutoCommit(false);
      try {
        // Insert the new row
        try (PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO player_history (player_uuid, track_id, played_at) VALUES (?, ?, ?)")) {
          ps.setString(1, playerUuid.toString());
          ps.setString(2, track.id());
          ps.setLong(3, System.currentTimeMillis());
          ps.executeUpdate();
        }

        // Trim to historyLimit (delete oldest beyond the cap)
        try (PreparedStatement ps =
            conn.prepareStatement(
                "DELETE FROM player_history WHERE player_uuid = ? AND row_id NOT IN ("
                    + "  SELECT row_id FROM player_history WHERE player_uuid = ?"
                    + "  ORDER BY played_at DESC LIMIT ?"
                    + ")")) {
          ps.setString(1, playerUuid.toString());
          ps.setString(2, playerUuid.toString());
          ps.setInt(3, historyLimit);
          ps.executeUpdate();
        }

        conn.commit();
      } catch (SQLException e) {
        conn.rollback();
        throw e;
      } finally {
        conn.setAutoCommit(true);
      }
    } catch (SQLException e) {
      plugin.getLogger().warning("[VibesInDev] Could not persist history: " + e.getMessage());
    }
  }

  /** Records or updates whether a player liked a track in their listening history. */
  public void recordTrackLiked(UUID playerUuid, String trackId, boolean liked) {
    if (playerUuid == null || trackId == null) return;
    String sql =
        "UPDATE player_history SET liked = ? WHERE row_id = (  SELECT row_id FROM player_history"
            + " WHERE player_uuid = ? AND track_id = ? ORDER BY played_at DESC LIMIT 1)";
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
                "INSERT INTO player_history (player_uuid, track_id, played_at, liked, skipped)"
                    + " VALUES (?, ?, ?, 1, 0)")) {
          insertPs.setString(1, playerUuid.toString());
          insertPs.setString(2, trackId);
          insertPs.setLong(3, System.currentTimeMillis());
          insertPs.executeUpdate();
        }
      }
    } catch (SQLException e) {
      plugin.getLogger().warning("[VibesInDev] Could not record track like: " + e.getMessage());
    }
  }

  /** Records that a track was skipped early by a player. */
  public void recordTrackSkipped(UUID playerUuid, String trackId) {
    if (playerUuid == null || trackId == null) return;
    String sql =
        "UPDATE player_history SET skipped = 1 WHERE row_id = (  SELECT row_id FROM player_history"
            + " WHERE player_uuid = ? AND track_id = ? ORDER BY played_at DESC LIMIT 1)";
    try (Connection conn = getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      ps.setString(2, trackId);
      ps.executeUpdate();
    } catch (SQLException e) {
      plugin.getLogger().warning("[VibesInDev] Could not record track skip: " + e.getMessage());
    }
  }

  /** Checks if a player has marked this track as liked. */
  public boolean isTrackLiked(UUID playerUuid, String trackId) {
    if (playerUuid == null || trackId == null) return false;
    String sql =
        "SELECT liked FROM player_history WHERE player_uuid = ? AND track_id = ? AND liked = 1"
            + " LIMIT 1";
    try (Connection conn = getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      ps.setString(2, trackId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    } catch (SQLException e) {
      return false;
    }
  }

  public java.util.List<Track> loadHistory(java.util.UUID playerUuid) {
    java.util.List<Track> result = new java.util.ArrayList<>();
    String sql =
        "SELECT ph.track_id AS id, COALESCE(t.title, ph.track_id) AS title, COALESCE(t.artist,"
            + " 'Unknown') AS artist, COALESCE(t.duration, 0) AS duration, COALESCE(t.source,"
            + " '') AS source FROM player_history ph LEFT JOIN tracks t ON ph.track_id = t.id "
            + "WHERE ph.player_uuid = ? ORDER BY ph.played_at DESC";
    try (Connection conn = getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          result.add(
              new Track(
                  rs.getString("id"),
                  rs.getString("title"),
                  rs.getString("artist"),
                  rs.getLong("duration"),
                  rs.getString("source")));
        }
      }
    } catch (SQLException e) {
      plugin.getLogger().warning("[VibesInDev] Could not load history: " + e.getMessage());
    }
    return result;
  }

  /** Clears all persisted history for a player. */
  public void clearPlayerHistory(java.util.UUID playerUuid) {
    try (Connection conn = getConnection();
        PreparedStatement ps =
            conn.prepareStatement("DELETE FROM player_history WHERE player_uuid = ?")) {
      ps.setString(1, playerUuid.toString());
      ps.executeUpdate();
    } catch (SQLException e) {
      plugin.getLogger().warning("[VibesInDev] Could not clear history: " + e.getMessage());
    }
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
          return new Track(
              rs.getString("id"),
              rs.getString("title"),
              rs.getString("artist"),
              rs.getLong("duration"),
              rs.getString("source"));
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
      Double loudness, Double dynamicRange, Double bpm, Double energy, long computedAt) {}

  public void saveTrackFeatures(
      String trackId, Double loudness, Double dynamicRange, Double bpm, Double energy) {
    recommendationDao.saveTrackFeatures(trackId, loudness, dynamicRange, bpm, energy);
  }

  public TrackFeatures getTrackFeatures(String trackId) {
    return recommendationDao.getTrackFeatures(trackId);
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
        affinityTsJson);
  }

  public void saveTasteProfile(
      UUID playerUuid,
      String affinitiesJson,
      String genresJson,
      String dislikesJson,
      String lineageJson,
      long lastSync,
      String genreMassJson) {
    recommendationDao.saveTasteProfile(
        playerUuid,
        affinitiesJson,
        genresJson,
        dislikesJson,
        lineageJson,
        lastSync,
        genreMassJson);
  }

  @Deprecated
  public void saveTasteProfile(
      UUID playerUuid,
      String affinitiesJson,
      String genresJson,
      String dislikesJson,
      String lineageJson,
      long lastSync) {
    recommendationDao.saveTasteProfile(
        playerUuid, affinitiesJson, genresJson, dislikesJson, lineageJson, lastSync, "{}", "{}");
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
