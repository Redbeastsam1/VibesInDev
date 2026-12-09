package dev.redbeastsam.vibesindev.cache;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.recommendation.PlayerTasteProfile;
import java.lang.reflect.Type;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

/**
 * Data access object encapsulating recommendation, taste profile, artist metadata, track features,
 * Spotify taste, and telemetry persistence against SQLite.
 */
public final class RecommendationDao {
  private static final Gson GSON = new Gson();
  private static final Type MAP_DOUBLE_TYPE = new TypeToken<Map<String, Double>>() {}.getType();
  private static final Type MAP_LONG_TYPE = new TypeToken<Map<String, Long>>() {}.getType();
  private static final Type MAP_SET_TYPE = new TypeToken<Map<String, Set<String>>>() {}.getType();
  private static final Type MAP_MAP_DOUBLE_TYPE =
      new TypeToken<Map<String, Map<String, Double>>>() {}.getType();
  private static final Type LIST_STRING_TYPE = new TypeToken<List<String>>() {}.getType();

  private static final String UPSERT_ARTIST_RELATION_SQL =
      "INSERT INTO artist_relations (a_norm, b_norm, kind, weight, source, fetched_at) VALUES (?,"
          + " ?, ?, ?, ?, ?) ON CONFLICT(a_norm, b_norm) DO UPDATE SET kind = excluded.kind,"
          + " weight = excluded.weight, source = excluded.source, fetched_at ="
          + " excluded.fetched_at";

  private final SqliteConnectionPool pool;
  private final Logger logger;
  private final Set<CompletableFuture<?>> pendingAsyncTasks = ConcurrentHashMap.newKeySet();

  public RecommendationDao(SqliteConnectionPool pool, Logger logger) {
    this.pool = Objects.requireNonNull(pool, "pool");
    this.logger = logger;
  }

  private void trackAsyncTask(Runnable task) {
    if (pool.isClosed()) {
      return;
    }
    CompletableFuture<Void> future =
        CompletableFuture.runAsync(
            () -> {
              if (pool.isClosed()) {
                return;
              }
              task.run();
            });
    pendingAsyncTasks.add(future);
    future.whenComplete((ignored, error) -> pendingAsyncTasks.remove(future));
  }

  void awaitPendingTasks(long timeoutMs) {
    if (pendingAsyncTasks.isEmpty() || timeoutMs <= 0) {
      return;
    }
    CompletableFuture<?>[] snapshot = pendingAsyncTasks.toArray(new CompletableFuture<?>[0]);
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

  private void logWarning(String message) {
    if (logger != null) {
      logger.warning(message);
    }
  }

  private static Track readTrack(ResultSet rs) throws SQLException {
    return new Track(
        rs.getString("id"),
        rs.getString("title"),
        rs.getString("artist"),
        rs.getLong("duration"),
        rs.getString("source"));
  }

  private static boolean isKnownArtist(String artist) {
    return artist != null && !artist.isBlank() && !artist.equalsIgnoreCase("unknown");
  }

  private static void bindArtistRelation(
      PreparedStatement ps,
      String aNorm,
      String bNorm,
      String kind,
      double weight,
      String source,
      long fetchedAt)
      throws SQLException {
    ps.setString(1, aNorm.toLowerCase(Locale.ROOT).trim());
    ps.setString(2, bNorm.toLowerCase(Locale.ROOT).trim());
    ps.setString(3, kind != null ? kind : "similar");
    ps.setDouble(4, Math.max(0.0, Math.min(1.0, weight)));
    ps.setString(5, source != null ? source : "UNKNOWN");
    ps.setLong(6, fetchedAt);
  }

  // =======================================================
  // RECOMMENDATION & COLLABORATIVE FILTERING QUERIES
  // =======================================================

  /** Returns the player's most listened artists with play counts from SQLite history. */
  public Map<String, Integer> getTopArtistsForPlayer(UUID playerUuid, int limit) {
    Map<String, Integer> result = new LinkedHashMap<>();
    String sql =
        "SELECT t.artist, COUNT(*) as play_count "
            + "FROM player_history ph JOIN tracks t ON ph.track_id = t.id "
            + "WHERE ph.player_uuid = ? "
            + "GROUP BY t.artist "
            + "ORDER BY play_count DESC "
            + "LIMIT ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String artist = rs.getString("artist");
          if (isKnownArtist(artist)) {
            result.put(artist, rs.getInt("play_count"));
          }
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error querying top artists: " + e.getMessage());
    }
    return result;
  }

  /** Collaborative filtering query: "Players who played Artist X also played Artist Y". */
  public List<String> getCoPlayedArtists(String seedArtist, int limit) {
    List<String> result = new ArrayList<>();
    if (seedArtist == null || seedArtist.isBlank()) return result;

    String sql =
        "SELECT t2.artist, COUNT(*) as coplay_count FROM player_history ph1 JOIN player_history ph2"
            + " ON ph1.player_uuid = ph2.player_uuid JOIN tracks t1 ON ph1.track_id = t1.id JOIN"
            + " tracks t2 ON ph2.track_id = t2.id WHERE LOWER(TRIM(t1.artist)) = LOWER(TRIM(?)) AND"
            + " LOWER(TRIM(t2.artist)) != LOWER(TRIM(?)) GROUP BY t2.artist ORDER BY coplay_count"
            + " DESC LIMIT ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seedArtist);
      ps.setString(2, seedArtist);
      ps.setInt(3, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String artist = rs.getString("artist");
          if (isKnownArtist(artist)) {
            result.add(artist);
          }
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error querying co-played artists: " + e.getMessage());
    }
    return result;
  }

  /** Surfaces cached tracks by a given artist. */
  public List<Track> getTracksByArtist(String artist, int limit) {
    List<Track> result = new ArrayList<>();
    if (artist == null || artist.isBlank()) return result;

    String sql =
        "SELECT id, title, artist, duration, source "
            + "FROM tracks "
            + "WHERE LOWER(TRIM(artist)) = LOWER(TRIM(?)) "
            + "ORDER BY last_used DESC "
            + "LIMIT ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, artist);
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          result.add(readTrack(rs));
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error querying tracks by artist: " + e.getMessage());
    }
    return result;
  }

  /** Surfaces the most popular tracks across the entire server. */
  public List<Track> getTrendingTracks(int limit) {
    List<Track> result = new ArrayList<>();
    String sql =
        "SELECT t.id, t.title, t.artist, t.duration, t.source, COUNT(ph.row_id) as total_plays "
            + "FROM tracks t "
            + "LEFT JOIN player_history ph ON t.id = ph.track_id "
            + "GROUP BY t.id "
            + "ORDER BY total_plays DESC, t.last_used DESC "
            + "LIMIT ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          result.add(readTrack(rs));
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error querying trending tracks: " + e.getMessage());
    }
    return result;
  }

  // =======================================================
  // TRACK FEATURES
  // =======================================================

  public void saveTrackFeatures(
      String trackId, Double loudness, Double dynamicRange, Double bpm, Double energy) {
    if (trackId == null || trackId.isBlank()) return;
    long now = System.currentTimeMillis();
    String sql =
        "INSERT INTO track_features (track_id, loudness, dynamic_range, bpm, energy, computed_at) "
            + "VALUES (?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(track_id) DO UPDATE SET "
            + "loudness = excluded.loudness, "
            + "dynamic_range = excluded.dynamic_range, "
            + "bpm = excluded.bpm, "
            + "energy = excluded.energy, "
            + "computed_at = excluded.computed_at;";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, trackId);
      if (loudness != null) ps.setDouble(2, loudness);
      else ps.setNull(2, Types.REAL);
      if (dynamicRange != null) ps.setDouble(3, dynamicRange);
      else ps.setNull(3, Types.REAL);
      if (bpm != null) ps.setDouble(4, bpm);
      else ps.setNull(4, Types.REAL);
      if (energy != null) ps.setDouble(5, energy);
      else ps.setNull(5, Types.REAL);
      ps.setLong(6, now);
      ps.executeUpdate();
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error saving track features: " + e.getMessage());
    }
  }

  public TrackCache.TrackFeatures getTrackFeatures(String trackId) {
    if (trackId == null || trackId.isBlank()) return null;
    String sql =
        "SELECT loudness, dynamic_range, bpm, energy, computed_at FROM track_features WHERE"
            + " track_id = ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, trackId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          Double loudness = rs.getObject("loudness") != null ? rs.getDouble("loudness") : null;
          Double dynamicRange =
              rs.getObject("dynamic_range") != null ? rs.getDouble("dynamic_range") : null;
          Double bpm = rs.getObject("bpm") != null ? rs.getDouble("bpm") : null;
          Double energy = rs.getObject("energy") != null ? rs.getDouble("energy") : null;
          long computedAt = rs.getLong("computed_at");
          return new TrackCache.TrackFeatures(loudness, dynamicRange, bpm, energy, computedAt);
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error querying track features: " + e.getMessage());
    }
    return null;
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
    if (playerUuid == null) return;
    String sql =
        "INSERT INTO player_taste_profiles (player_uuid, affinities_json, genres_json,"
            + " dislikes_json, lineage_json, last_sync, genre_mass_json, affinity_ts_json,"
            + " explore_ratio) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(player_uuid) DO"
            + " UPDATE SET affinities_json = excluded.affinities_json, genres_json ="
            + " excluded.genres_json, dislikes_json = excluded.dislikes_json, lineage_json ="
            + " excluded.lineage_json, last_sync = excluded.last_sync, genre_mass_json ="
            + " excluded.genre_mass_json, affinity_ts_json = excluded.affinity_ts_json,"
            + " explore_ratio = excluded.explore_ratio;";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      ps.setString(2, affinitiesJson != null ? affinitiesJson : "{}");
      ps.setString(3, genresJson != null ? genresJson : "{}");
      ps.setString(4, dislikesJson != null ? dislikesJson : "{}");
      ps.setString(5, lineageJson != null ? lineageJson : "{}");
      ps.setLong(6, lastSync);
      ps.setString(7, genreMassJson != null ? genreMassJson : "{}");
      ps.setString(8, affinityTsJson != null ? affinityTsJson : "{}");
      ps.setDouble(9, exploreRatio);
      ps.executeUpdate();
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error saving player taste profile to SQLite: " + e.getMessage());
    }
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
    saveTasteProfile(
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

  public void saveTasteProfile(
      UUID playerUuid,
      String affinitiesJson,
      String genresJson,
      String dislikesJson,
      String lineageJson,
      long lastSync,
      String genreMassJson) {
    saveTasteProfile(
        playerUuid,
        affinitiesJson,
        genresJson,
        dislikesJson,
        lineageJson,
        lastSync,
        genreMassJson,
        "{}");
  }

  @Deprecated
  public void saveTasteProfile(
      UUID playerUuid,
      String affinitiesJson,
      String genresJson,
      String dislikesJson,
      String lineageJson,
      long lastSync) {
    saveTasteProfile(
        playerUuid, affinitiesJson, genresJson, dislikesJson, lineageJson, lastSync, "{}", "{}");
  }

  public TrackCache.TasteProfileSnapshot loadTasteProfile(UUID playerUuid) {
    if (playerUuid == null) return null;
    String sql =
        "SELECT affinities_json, genres_json, dislikes_json, lineage_json, last_sync,"
            + " genre_mass_json, affinity_ts_json, explore_ratio FROM player_taste_profiles WHERE"
            + " player_uuid = ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          String affJson = rs.getString("affinities_json");
          String genJson = rs.getString("genres_json");
          String disJson = rs.getString("dislikes_json");
          String linJson = rs.getString("lineage_json");
          long lastSync = rs.getLong("last_sync");
          String massJson = null;
          try {
            massJson = rs.getString("genre_mass_json");
          } catch (SQLException ignored) {
          }
          String tsJson = null;
          try {
            tsJson = rs.getString("affinity_ts_json");
          } catch (SQLException ignored) {
          }

          double exploreRatio = 0.20;
          try {
            double er = rs.getDouble("explore_ratio");
            if (!rs.wasNull() && er > 0.0) {
              exploreRatio = er;
            }
          } catch (SQLException ignored) {
          }

          Map<String, Double> affinities =
              affJson != null && !affJson.isBlank()
                  ? GSON.fromJson(affJson, MAP_DOUBLE_TYPE)
                  : Collections.emptyMap();
          Map<String, Double> genres =
              genJson != null && !genJson.isBlank()
                  ? GSON.fromJson(genJson, MAP_DOUBLE_TYPE)
                  : Collections.emptyMap();
          Map<String, Long> dislikes =
              disJson != null && !disJson.isBlank()
                  ? GSON.fromJson(disJson, MAP_LONG_TYPE)
                  : Collections.emptyMap();
          Map<String, Set<String>> lineage =
              linJson != null && !linJson.isBlank()
                  ? GSON.fromJson(linJson, MAP_SET_TYPE)
                  : Collections.emptyMap();
          Map<String, Long> affinityTimestamps =
              tsJson != null && !tsJson.isBlank()
                  ? GSON.fromJson(tsJson, MAP_LONG_TYPE)
                  : Collections.emptyMap();

          Map<String, Double> playMass = null;
          Map<String, Double> spotifyMass = null;

          if (massJson != null && !massJson.isBlank() && !massJson.equals("{}")) {
            try {
              Map<String, Map<String, Double>> parsedMasses =
                  GSON.fromJson(massJson, MAP_MAP_DOUBLE_TYPE);
              if (parsedMasses != null) {
                playMass = parsedMasses.get("play");
                spotifyMass = parsedMasses.get("spotify");
              }
            } catch (Exception e) {
              try {
                playMass = GSON.fromJson(massJson, MAP_DOUBLE_TYPE);
              } catch (Exception ignored) {
              }
            }
          }

          return new TrackCache.TasteProfileSnapshot(
              affinities != null ? affinities : Collections.emptyMap(),
              genres != null ? genres : Collections.emptyMap(),
              dislikes != null ? dislikes : Collections.emptyMap(),
              lineage != null ? lineage : Collections.emptyMap(),
              lastSync,
              playMass,
              spotifyMass,
              affinityTimestamps != null ? affinityTimestamps : Collections.emptyMap(),
              exploreRatio);
        }
      }
    } catch (Exception e) {
      logWarning("[VibesInDev] Error loading player taste profile from SQLite: " + e.getMessage());
    }
    return null;
  }

  public List<PlayerTasteProfile.FatigueEntry> getRecentFatigueHistory(
      UUID playerUuid, int limit, long maxAgeMs) {
    List<PlayerTasteProfile.FatigueEntry> list = new ArrayList<>();
    if (playerUuid == null) return list;
    long cutoff = System.currentTimeMillis() - maxAgeMs;
    String sql =
        "SELECT ph.track_id, COALESCE(t.artist, 'unknown') AS artist, COALESCE(t.title, '') AS"
            + " title, ph.played_at FROM player_history ph LEFT JOIN tracks t ON ph.track_id ="
            + " t.id WHERE ph.player_uuid = ? AND ph.played_at > ? ORDER BY ph.played_at ASC"
            + " LIMIT ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      ps.setLong(2, cutoff);
      ps.setInt(3, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String trackId = rs.getString("track_id");
          String artist = rs.getString("artist");
          String title = rs.getString("title");
          long playedAt = rs.getLong("played_at");
          list.add(
              new PlayerTasteProfile.FatigueEntry(
                  trackId != null ? trackId : "",
                  artist != null ? artist : "unknown",
                  title != null ? title : "",
                  playedAt));
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error loading fatigue history: " + e.getMessage());
    }
    return list;
  }

  // =======================================================
  // ARTIST GENRE CACHE (Phase 2.1)
  // =======================================================

  public TrackCache.CachedArtistGenres getCachedArtistGenres(String artistNorm) {
    if (artistNorm == null || artistNorm.isBlank()) return null;
    String sql = "SELECT genres_json, source, fetched_at FROM artist_genres WHERE artist_norm = ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, artistNorm.toLowerCase(Locale.ROOT).trim());
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          String json = rs.getString("genres_json");
          String src = rs.getString("source");
          long ts = rs.getLong("fetched_at");
          List<String> list =
              (json != null && !json.isBlank())
                  ? GSON.fromJson(json, LIST_STRING_TYPE)
                  : Collections.emptyList();
          return new TrackCache.CachedArtistGenres(
              list != null ? list : Collections.emptyList(), src, ts);
        }
      }
    } catch (Exception e) {
      logWarning("[VibesInDev] Error reading artist_genres: " + e.getMessage());
    }
    return null;
  }

  public void saveArtistGenres(String artistNorm, List<String> genres, String source) {
    if (artistNorm == null || artistNorm.isBlank()) return;
    String sql =
        "INSERT INTO artist_genres (artist_norm, genres_json, source, fetched_at) VALUES (?, ?, ?,"
            + " ?) ON CONFLICT(artist_norm) DO UPDATE SET genres_json = excluded.genres_json,"
            + " source = excluded.source, fetched_at = excluded.fetched_at";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, artistNorm.toLowerCase(Locale.ROOT).trim());
      ps.setString(2, GSON.toJson(genres != null ? genres : Collections.emptyList()));
      ps.setString(3, source != null ? source : "UNKNOWN");
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error saving artist_genres: " + e.getMessage());
    }
  }

  // =======================================================
  // ARTIST RELATIONS / DATA-DRIVEN LINEAGE (Phase 4.1)
  // =======================================================

  public void saveArtistRelation(
      String aNorm, String bNorm, String kind, double weight, String source) {
    if (aNorm == null || bNorm == null || aNorm.isBlank() || bNorm.isBlank()) return;
    long now = System.currentTimeMillis();
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(UPSERT_ARTIST_RELATION_SQL)) {
      bindArtistRelation(ps, aNorm, bNorm, kind, weight, source, now);
      ps.executeUpdate();
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error saving artist_relation: " + e.getMessage());
    }
  }

  public void saveArtistRelations(List<TrackCache.ArtistRelation> relations) {
    if (relations == null || relations.isEmpty()) return;
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(UPSERT_ARTIST_RELATION_SQL)) {
      for (TrackCache.ArtistRelation rel : relations) {
        if (rel == null || rel.aNorm() == null || rel.bNorm() == null) continue;
        bindArtistRelation(
            ps,
            rel.aNorm(),
            rel.bNorm(),
            rel.kind(),
            rel.weight(),
            rel.source(),
            rel.fetchedAt() > 0 ? rel.fetchedAt() : System.currentTimeMillis());
        ps.addBatch();
      }
      ps.executeBatch();
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error batch saving artist_relations: " + e.getMessage());
    }
  }

  public Map<String, Double> getArtistRelations(String artistNorm) {
    if (artistNorm == null || artistNorm.isBlank()) return Collections.emptyMap();
    String sql = "SELECT b_norm, weight FROM artist_relations WHERE a_norm = ?";
    Map<String, Double> map = new HashMap<>();
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, artistNorm.toLowerCase(Locale.ROOT).trim());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          map.put(rs.getString("b_norm"), rs.getDouble("weight"));
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error reading artist_relations: " + e.getMessage());
    }
    return map;
  }

  public List<TrackCache.ArtistRelation> getAllArtistRelations() {
    String sql = "SELECT a_norm, b_norm, kind, weight, source, fetched_at FROM artist_relations";
    List<TrackCache.ArtistRelation> list = new ArrayList<>();
    try (Connection conn = pool.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      while (rs.next()) {
        list.add(
            new TrackCache.ArtistRelation(
                rs.getString("a_norm"),
                rs.getString("b_norm"),
                rs.getString("kind"),
                rs.getDouble("weight"),
                rs.getString("source"),
                rs.getLong("fetched_at")));
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error reading all artist_relations: " + e.getMessage());
    }
    return list;
  }

  // =======================================================
  // RECOMMENDATION TELEMETRY (Phase 0 / Phase 5.1)
  // =======================================================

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
      List<TrackCache.CandidateTelemetry> candidates) {
    if (pool.isClosed()) {
      return;
    }
    trackAsyncTask(
        () -> {
          if (pool.isClosed()) {
            return;
          }
          String insertImpression =
              "INSERT INTO rec_impressions (impression_id, ts, player_uuid, party_uuid,"
                  + " seed_track_id, engine_version, model_version, requested_mode, effective_mode,"
                  + " mode_probability, mode_fallbacks_json, relaxation_level, raw_candidates,"
                  + " eligible_candidates, rejection_counts_json, provider_status_json, latency_ms,"
                  + " selected_track_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                  + " ?)";
          String insertCandidate =
              "INSERT INTO rec_candidates (impression_id, track_id, rank, source, score,"
                  + " heuristic_score, learned_score, selection_probability, selected,"
                  + " features_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

          try (Connection conn = pool.getConnection()) {
            boolean oldAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
              try (PreparedStatement ps = conn.prepareStatement(insertImpression)) {
                ps.setString(1, impressionId);
                ps.setLong(2, ts);
                ps.setString(3, playerUuid != null ? playerUuid.toString() : "");
                ps.setString(4, partyUuid != null ? partyUuid.toString() : null);
                ps.setString(5, seedTrackId);
                ps.setString(6, engineVersion != null ? engineVersion : "v1");
                ps.setString(7, modelVersion);
                ps.setString(8, requestedMode);
                ps.setString(9, effectiveMode);
                ps.setDouble(10, modeProbability);
                ps.setString(11, modeFallbacksJson);
                ps.setInt(12, relaxationLevel);
                ps.setInt(13, rawCandidates);
                ps.setInt(14, eligibleCandidates);
                ps.setString(15, rejectionCountsJson);
                ps.setString(16, providerStatusJson);
                ps.setLong(17, latencyMs);
                ps.setString(18, selectedTrackId);
                ps.executeUpdate();
              }

              if (candidates != null && !candidates.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement(insertCandidate)) {
                  for (TrackCache.CandidateTelemetry c : candidates) {
                    ps.setString(1, impressionId);
                    ps.setString(2, c.trackId());
                    ps.setInt(3, c.rank());
                    ps.setString(4, c.source());
                    ps.setDouble(5, c.score());
                    ps.setDouble(6, c.heuristicScore());
                    if (c.learnedScore() != null) {
                      ps.setDouble(7, c.learnedScore());
                    } else {
                      ps.setNull(7, Types.REAL);
                    }
                    ps.setDouble(8, c.selectionProbability());
                    ps.setInt(9, c.selected() ? 1 : 0);
                    ps.setString(10, c.featuresJson());
                    ps.addBatch();
                  }
                  ps.executeBatch();
                }
              }
              conn.commit();
            } catch (SQLException e) {
              try {
                conn.rollback();
              } catch (SQLException rollbackEx) {
                e.addSuppressed(rollbackEx);
              }
              throw e;
            } finally {
              try {
                conn.setAutoCommit(oldAutoCommit);
              } catch (SQLException ignored) {
              }
            }
          } catch (SQLException e) {
            if (!pool.isClosed()) {
              logWarning("[VibesInDev] Error logging recommendation telemetry: " + e.getMessage());
            }
          }
        });
  }

  public void updateRecImpressionOutcome(String impressionId, double completion, String outcome) {
    if (impressionId == null || impressionId.isBlank() || pool.isClosed()) return;
    trackAsyncTask(
        () -> {
          if (pool.isClosed()) {
            return;
          }
          String sql =
              "UPDATE rec_impressions SET completion = ?, outcome = ? WHERE impression_id = ?";
          try (Connection conn = pool.getConnection();
              PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setDouble(1, completion);
            ps.setString(2, outcome);
            ps.setString(3, impressionId);
            ps.executeUpdate();
          } catch (SQLException e) {
            if (!pool.isClosed()) {
              logWarning("[VibesInDev] Error updating recommendation outcome: " + e.getMessage());
            }
          }
        });
  }

  public void pruneRecTelemetry(int retentionDays) {
    if (retentionDays <= 0 || pool.isClosed()) return;
    trackAsyncTask(
        () -> {
          if (pool.isClosed()) {
            return;
          }
          long cutoff = System.currentTimeMillis() - (retentionDays * 86_400_000L);
          String deleteImpr = "DELETE FROM rec_impressions WHERE ts < ?";
          String deleteCand =
              "DELETE FROM rec_candidates WHERE impression_id NOT IN (SELECT impression_id FROM"
                  + " rec_impressions)";
          try (Connection conn = pool.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(deleteImpr)) {
              ps.setLong(1, cutoff);
              ps.executeUpdate();
            }
            try (Statement stmt = conn.createStatement()) {
              stmt.execute(deleteCand);
            }
          } catch (SQLException e) {
            if (!pool.isClosed()) {
              logWarning("[VibesInDev] Error pruning recommendation telemetry: " + e.getMessage());
            }
          }
        });
  }

  public TrackCache.TelemetryStats getRecommendationStats(int lastDays) {
    long cutoff = System.currentTimeMillis() - (Math.max(1, lastDays) * 86_400_000L);
    int total = 0, v2 = 0, v1 = 0, solo = 0, party = 0;
    int completed = 0, earlySkip = 0, lateSkip = 0;
    List<Long> latencies = new ArrayList<>();
    Map<String, Integer> modeCounts = new HashMap<>();
    Map<String, Integer> relaxationLevels = new HashMap<>();
    Map<String, Integer> sourceCounts = new HashMap<>();

    String imprSql =
        "SELECT engine_version, party_uuid, effective_mode, relaxation_level, latency_ms, outcome "
            + "FROM rec_impressions WHERE ts >= ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(imprSql)) {
      ps.setLong(1, cutoff);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          total++;
          String eng = rs.getString("engine_version");
          if ("v2".equalsIgnoreCase(eng)) v2++;
          else v1++;
          String partyUuid = rs.getString("party_uuid");
          if (partyUuid != null && !partyUuid.isBlank()) party++;
          else solo++;

          String mode = rs.getString("effective_mode");
          if (mode != null) modeCounts.merge(mode, 1, Integer::sum);

          int lvl = rs.getInt("relaxation_level");
          relaxationLevels.merge("L" + lvl, 1, Integer::sum);

          latencies.add(rs.getLong("latency_ms"));

          String outcome = rs.getString("outcome");
          if (outcome != null) {
            if ("COMPLETED".equalsIgnoreCase(outcome)) completed++;
            else if ("SKIPPED_EARLY".equalsIgnoreCase(outcome)) earlySkip++;
            else if ("SKIPPED_LATE".equalsIgnoreCase(outcome)) lateSkip++;
          }
        }
      }

      String candSql =
          "SELECT c.source, count(*) as cnt FROM rec_candidates c "
              + "JOIN rec_impressions i ON c.impression_id = i.impression_id "
              + "WHERE c.selected = 1 AND i.ts >= ? GROUP BY c.source";
      try (PreparedStatement ps2 = conn.prepareStatement(candSql)) {
        ps2.setLong(1, cutoff);
        try (ResultSet rs2 = ps2.executeQuery()) {
          while (rs2.next()) {
            String src = rs2.getString("source");
            if (src != null) sourceCounts.put(src, rs2.getInt("cnt"));
          }
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Error fetching recommendation stats: " + e.getMessage());
    }

    Collections.sort(latencies);
    long p50 = 0, p95 = 0;
    if (!latencies.isEmpty()) {
      p50 = latencies.get((int) (latencies.size() * 0.50));
      p95 = latencies.get(Math.min(latencies.size() - 1, (int) (latencies.size() * 0.95)));
    }

    int totalEvaluatedOutcomes = completed + earlySkip + lateSkip;
    double compRate =
        totalEvaluatedOutcomes > 0 ? (double) completed / totalEvaluatedOutcomes : 0.0;
    double skipRate =
        totalEvaluatedOutcomes > 0 ? (double) earlySkip / totalEvaluatedOutcomes : 0.0;

    return new TrackCache.TelemetryStats(
        total,
        v2,
        v1,
        solo,
        party,
        totalEvaluatedOutcomes,
        completed,
        earlySkip,
        lateSkip,
        compRate,
        skipRate,
        p50,
        p95,
        modeCounts,
        sourceCounts,
        relaxationLevels);
  }

  // =======================================================
  // SPOTIFY TASTE & HISTORY RECOMMENDATION QUERIES
  // =======================================================

  public void savePlayerSpotifyTracks(UUID playerUuid, String source, List<Track> tracks) {
    if (playerUuid == null || source == null || tracks == null || tracks.isEmpty()) return;
    long now = System.currentTimeMillis();
    String sql =
        "INSERT OR REPLACE INTO player_spotify_tracks (player_uuid, track_id, source, title,"
            + " artist, duration_s, added_at, synced_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (Track t : tracks) {
        if (t == null || t.id() == null || t.id().isBlank()) continue;
        ps.setString(1, playerUuid.toString());
        ps.setString(2, t.id());
        ps.setString(3, source);
        ps.setString(4, t.title() != null ? t.title() : "");
        ps.setString(5, t.artist() != null ? t.artist() : "");
        ps.setLong(6, t.durationSeconds());
        ps.setLong(7, now);
        ps.setLong(8, now);
        ps.addBatch();
      }
      ps.executeBatch();
    } catch (SQLException e) {
      logWarning("[VibesInDev] Failed to save player Spotify tracks: " + e.getMessage());
    }
  }

  public List<Track> getPlayerSpotifyTracks(UUID playerUuid, int limit) {
    List<Track> list = new ArrayList<>();
    if (playerUuid == null) return list;
    String sql =
        "SELECT track_id, title, artist, duration_s, source FROM player_spotify_tracks "
            + "WHERE player_uuid = ? ORDER BY synced_at DESC LIMIT ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String trackId = rs.getString("track_id");
          String title = rs.getString("title");
          String artist = rs.getString("artist");
          long dur = rs.getLong("duration_s");
          String lazyUrl = "spotify-lazy:" + artist + " - " + title + "::" + dur;
          list.add(new Track(trackId, title, artist, dur, lazyUrl));
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Failed to get player Spotify tracks: " + e.getMessage());
    }
    return list;
  }

  public List<Track> getLikedTracksForPlayer(UUID playerUuid, int limit) {
    List<Track> list = new ArrayList<>();
    if (playerUuid == null) return list;
    String sql =
        "SELECT ph.track_id AS id, COALESCE(t.title, ph.track_id) AS title, COALESCE(t.artist,"
            + " 'Unknown') AS artist, COALESCE(t.duration, 0) AS duration, COALESCE(t.source,"
            + " '') AS source FROM player_history ph LEFT JOIN tracks t ON ph.track_id = t.id "
            + "WHERE ph.player_uuid = ? AND ph.liked = 1 "
            + "GROUP BY ph.track_id "
            + "ORDER BY MAX(ph.played_at) DESC LIMIT ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(readTrack(rs));
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Failed to get liked tracks for player: " + e.getMessage());
    }
    return list;
  }

  public List<Track> getTopPlayedTracksForPlayer(UUID playerUuid, int limit, long maxAgeMs) {
    List<Track> list = new ArrayList<>();
    if (playerUuid == null) return list;
    long cutoff = System.currentTimeMillis() - maxAgeMs;
    String sql =
        "SELECT ph.track_id AS id, COALESCE(t.title, ph.track_id) AS title, COALESCE(t.artist,"
            + " 'Unknown') AS artist, COALESCE(t.duration, 0) AS duration, COALESCE(t.source,"
            + " '') AS source, COUNT(*) as play_count FROM player_history ph LEFT JOIN tracks t ON"
            + " ph.track_id = t.id WHERE ph.player_uuid = ? AND ph.played_at > ? "
            + "GROUP BY ph.track_id "
            + "ORDER BY play_count DESC, MAX(ph.played_at) DESC LIMIT ?";
    try (Connection conn = pool.getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      ps.setLong(2, cutoff);
      ps.setInt(3, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(readTrack(rs));
        }
      }
    } catch (SQLException e) {
      logWarning("[VibesInDev] Failed to get top played tracks for player: " + e.getMessage());
    }
    return list;
  }
}
