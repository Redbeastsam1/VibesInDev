package dev.redbeastsam.vibesindev.cache;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.reflect.TypeToken;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.recommendation.PlayerTasteProfile;
import java.lang.reflect.Type;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Data access object encapsulating recommendation, taste profile, artist metadata, track features,
 * Spotify taste, and telemetry persistence against SQLite.
 */
public final class RecommendationDao {
  private static final Gson GSON = new Gson();
  private static final Type MAP_DOUBLE_TYPE = new TypeToken<Map<String, Double>>() {}.getType();
  private static final Type MAP_LONG_TYPE = new TypeToken<Map<String, Long>>() {}.getType();
  private static final Type LINEAGE_TYPE = new TypeToken<Map<String, JsonElement>>() {}.getType();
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
  private final AsyncTaskTracker asyncTasks;

  public RecommendationDao(SqliteConnectionPool pool, Logger logger) {
    this.pool = Objects.requireNonNull(pool, "pool");
    this.logger = logger;
    this.asyncTasks = new AsyncTaskTracker(pool::isClosed);
  }

  void awaitPendingTasks(long timeoutMs) {
    asyncTasks.await(timeoutMs);
  }

  private void logWarning(String message) {
    SqliteConnectionPool.logWarning(logger, message);
  }

  private static String normalizeArtist(String artist) {
    return artist.toLowerCase(Locale.ROOT).trim();
  }

  private static boolean isKnownArtist(String artist) {
    return artist != null && !artist.isBlank() && !artist.equalsIgnoreCase("unknown");
  }

  private static void setNullableDouble(PreparedStatement ps, int index, Double value)
      throws SQLException {
    if (value != null) {
      ps.setDouble(index, value);
    } else {
      ps.setNull(index, Types.REAL);
    }
  }

  private static Double getNullableDouble(ResultSet rs, String column) throws SQLException {
    return rs.getObject(column) != null ? rs.getDouble(column) : null;
  }

  private static String getStringQuietly(ResultSet rs, String column) {
    try {
      return rs.getString(column);
    } catch (SQLException ignored) {
      return null;
    }
  }

  private static <K, V> Map<K, V> fromJsonMap(String json, Type type) {
    if (json == null || json.isBlank()) {
      return Collections.emptyMap();
    }
    Map<K, V> parsed = GSON.fromJson(json, type);
    return parsed != null ? parsed : Collections.emptyMap();
  }

  private static String nonNull(String value, String fallback) {
    return value != null ? value : fallback;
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
    ps.setString(1, normalizeArtist(aNorm));
    ps.setString(2, normalizeArtist(bNorm));
    ps.setString(3, nonNull(kind, "similar"));
    ps.setDouble(4, Math.max(0.0, Math.min(1.0, weight)));
    ps.setString(5, nonNull(source, "UNKNOWN"));
    ps.setLong(6, fetchedAt);
  }

  // =======================================================
  // RECOMMENDATION & COLLABORATIVE FILTERING QUERIES
  // =======================================================

  // Legacy rows lack an outcome. Keep their unskipped plays, never count a like-only row.
  private static final String PLAYED =
      "COALESCE(ph.skipped,0) = 0 AND (ph.outcome IS NULL OR ph.outcome = 'COMPLETED')";

  /** Returns the player's most listened artists with play counts from SQLite history. */
  public Map<String, Integer> getTopArtistsForPlayer(UUID playerUuid, int limit) {
    String sql =
        "SELECT t.artist, COUNT(*) as play_count "
            + "FROM player_history ph JOIN tracks t ON ph.track_id = t.id "
            + "WHERE ph.player_uuid = ? AND " + PLAYED + " "
            + "GROUP BY t.artist "
            + "ORDER BY play_count DESC "
            + "LIMIT ?";
    return pool.query(
        sql,
        ps -> {
          ps.setString(1, playerUuid.toString());
          ps.setInt(2, limit);
        },
        rs -> {
          Map<String, Integer> result = new LinkedHashMap<>();
          while (rs.next()) {
            String artist = rs.getString("artist");
            if (isKnownArtist(artist)) {
              result.put(artist, rs.getInt("play_count"));
            }
          }
          return result;
        },
        new LinkedHashMap<>(),
        logger,
        "[VibesInDev] Error querying top artists");
  }

  /** Collaborative filtering query: "Players who played Artist X also played Artist Y". */
  public List<String> getCoPlayedArtists(String seedArtist, int limit) {
    if (seedArtist == null || seedArtist.isBlank()) return new ArrayList<>();
    String sql =
        "WITH listens AS (SELECT DISTINCT ph.player_uuid AS listener, LOWER(TRIM(t.artist)) AS artist "
            + "FROM player_history ph JOIN tracks t ON ph.track_id = t.id WHERE " + PLAYED
            + " AND LOWER(TRIM(t.artist)) NOT IN ('','unknown','n/a')), "
            + "audience AS (SELECT artist, COUNT(*) AS listeners FROM listens GROUP BY artist) "
            + "SELECT b.artist FROM listens a JOIN listens b ON a.listener = b.listener "
            + "JOIN audience ON b.artist = audience.artist "
            + "WHERE a.artist = LOWER(TRIM(?)) AND b.artist != LOWER(TRIM(?)) "
            + "GROUP BY b.artist ORDER BY 1.0 * COUNT(*) * COUNT(*) / audience.listeners DESC,"
            + " COUNT(*) DESC, b.artist LIMIT ?";
    return pool.queryList(
        sql,
        ps -> {
          ps.setString(1, seedArtist);
          ps.setString(2, seedArtist);
          ps.setInt(3, limit);
        },
        rs -> {
          String artist = rs.getString("artist");
          return isKnownArtist(artist) ? artist : null;
        },
        logger,
        "[VibesInDev] Error querying co-played artists");
  }

  /** Surfaces cached tracks by a given artist. */
  public List<Track> getTracksByArtist(String artist, int limit) {
    if (artist == null || artist.isBlank()) return new ArrayList<>();
    String sql =
        "SELECT id, title, artist, duration, source "
            + "FROM tracks "
            + "WHERE LOWER(TRIM(artist)) = LOWER(TRIM(?)) "
            + "ORDER BY last_used DESC "
            + "LIMIT ?";
    return pool.queryList(
        sql,
        ps -> {
          ps.setString(1, artist);
          ps.setInt(2, limit);
        },
        SqliteConnectionPool::readTrack,
        logger,
        "[VibesInDev] Error querying tracks by artist");
  }

  /** Surfaces the most popular tracks across the entire server. */
  public List<Track> getTrendingTracks(int limit) {
    String sql =
        "SELECT t.id, t.title, t.artist, t.duration, t.source, COUNT(ph.row_id) as total_plays "
            + "FROM tracks t "
            + "JOIN player_history ph ON t.id = ph.track_id AND " + PLAYED + " "
            + "GROUP BY t.id "
            + "ORDER BY total_plays DESC, t.last_used DESC "
            + "LIMIT ?";
    return pool.queryList(
        sql,
        ps -> ps.setInt(1, limit),
        SqliteConnectionPool::readTrack,
        logger,
        "[VibesInDev] Error querying trending tracks");
  }

  // =======================================================
  // TRACK FEATURES
  // =======================================================

  public void saveTrackFeatures(
      String trackId, Double loudness, Double dynamicRange, Double bpm, Double energy) {
    saveTrackFeatures(trackId, loudness, dynamicRange, bpm, energy, null);
  }

  public void saveTrackFeatures(
      String trackId, Double loudness, Double dynamicRange, Double bpm, Double energy, Double activity) {
    if (trackId == null || trackId.isBlank()) return;
    long now = System.currentTimeMillis();
    String sql =
        "INSERT INTO track_features (track_id, loudness, dynamic_range, bpm, energy, activity, computed_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(track_id) DO UPDATE SET "
            + "loudness = COALESCE(excluded.loudness, track_features.loudness), "
            + "dynamic_range = COALESCE(excluded.dynamic_range, track_features.dynamic_range), "
            + "bpm = COALESCE(excluded.bpm, track_features.bpm), "
            + "energy = COALESCE(excluded.energy, track_features.energy), "
            + "activity = COALESCE(excluded.activity, track_features.activity), "
            + "computed_at = excluded.computed_at;";
    pool.update(
        sql,
        ps -> {
          ps.setString(1, trackId);
          setNullableDouble(ps, 2, loudness);
          setNullableDouble(ps, 3, dynamicRange);
          setNullableDouble(ps, 4, bpm);
          setNullableDouble(ps, 5, energy);
          setNullableDouble(ps, 6, activity);
          ps.setLong(7, now);
        },
        logger,
        "[VibesInDev] Error saving track features");
  }

  private static TrackCache.TrackFeatures readTrackFeatures(ResultSet rs) throws SQLException {
    return new TrackCache.TrackFeatures(
        getNullableDouble(rs, "loudness"),
        getNullableDouble(rs, "dynamic_range"),
        getNullableDouble(rs, "bpm"),
        getNullableDouble(rs, "energy"),
        getNullableDouble(rs, "activity"),
        rs.getLong("computed_at"));
  }

  public TrackCache.TrackFeatures getTrackFeatures(String trackId) {
    if (trackId == null || trackId.isBlank()) return null;
    String sql =
        "SELECT loudness, dynamic_range, bpm, energy, activity, computed_at FROM track_features WHERE"
            + " track_id = ?";
    return pool.query(
        sql,
        ps -> ps.setString(1, trackId),
        rs -> rs.next() ? readTrackFeatures(rs) : null,
        null,
        logger,
        "[VibesInDev] Error querying track features");
  }

  public Map<String, TrackCache.TrackFeatures> getTrackFeaturesBatch(Collection<String> trackIds) {
    if (trackIds == null || trackIds.isEmpty()) {
      return Collections.emptyMap();
    }
    List<String> uniqueIds = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (String id : trackIds) {
      if (id != null && !id.isBlank() && seen.add(id)) {
        uniqueIds.add(id);
      }
    }
    if (uniqueIds.isEmpty()) {
      return Collections.emptyMap();
    }

    Map<String, TrackCache.TrackFeatures> result = new HashMap<>();
    final int chunkSize = 500;
    try (Connection conn = pool.getConnection()) {
      for (int start = 0; start < uniqueIds.size(); start += chunkSize) {
        int end = Math.min(uniqueIds.size(), start + chunkSize);
        List<String> chunk = uniqueIds.subList(start, end);
        String placeholders = String.join(", ", Collections.nCopies(chunk.size(), "?"));
        String sql =
            "SELECT track_id, loudness, dynamic_range, bpm, energy, activity, computed_at FROM"
                + " track_features WHERE track_id IN ("
                + placeholders
                + ")";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          for (int i = 0; i < chunk.size(); i++) {
            ps.setString(i + 1, chunk.get(i));
          }
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              result.put(rs.getString("track_id"), readTrackFeatures(rs));
            }
          }
        }
      }
    } catch (SQLException e) {
      if (!pool.isClosed()) {
        logWarning("[VibesInDev] Error batch querying track features: " + e.getMessage());
      }
    }
    return result;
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
    pool.update(
        sql,
        ps -> {
          ps.setString(1, playerUuid.toString());
          ps.setString(2, nonNull(affinitiesJson, "{}"));
          ps.setString(3, nonNull(genresJson, "{}"));
          ps.setString(4, nonNull(dislikesJson, "{}"));
          ps.setString(5, nonNull(lineageJson, "{}"));
          ps.setLong(6, lastSync);
          ps.setString(7, nonNull(genreMassJson, "{}"));
          ps.setString(8, nonNull(affinityTsJson, "{}"));
          ps.setDouble(9, exploreRatio);
        },
        logger,
        "[VibesInDev] Error saving player taste profile to SQLite");
  }

  public TrackCache.TasteProfileSnapshot loadTasteProfile(UUID playerUuid) {
    if (playerUuid == null) return null;
    String sql =
        "SELECT affinities_json, genres_json, dislikes_json, lineage_json, last_sync,"
            + " genre_mass_json, affinity_ts_json, explore_ratio FROM player_taste_profiles WHERE"
            + " player_uuid = ?";
    // Only an absent row is a new listener. A failed read must prevent an empty save.
    try (Connection conn = pool.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, playerUuid.toString());
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String massJson = getStringQuietly(rs, "genre_mass_json");
        String tsJson = getStringQuietly(rs, "affinity_ts_json");

        double exploreRatio = 0.20;
        try {
          double er = rs.getDouble("explore_ratio");
          if (!rs.wasNull() && er > 0.0) {
            exploreRatio = er;
          }
        } catch (SQLException ignored) {
        }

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

        // Older profiles stored each artist's neighbors as an array, with implicit weight 1.
        // Weighted rows keep their confidence across reconnects without a schema migration.
        Map<String, JsonElement> links = fromJsonMap(rs.getString("lineage_json"), LINEAGE_TYPE);
        Map<String, Set<String>> lineage = new HashMap<>();
        Map<String, Map<String, Double>> strengths = new HashMap<>();
        links.forEach((artist, value) -> {
          if (value.isJsonArray()) {
            Set<String> names = new HashSet<>();
            for (var name : value.getAsJsonArray()) names.add(name.getAsString());
            lineage.put(artist, names);
          } else if (value.isJsonObject()) {
            Map<String, Double> weights = GSON.fromJson(value, MAP_DOUBLE_TYPE);
            weights.values().removeIf(w -> w == null || !Double.isFinite(w) || w <= 0);
            weights.replaceAll((name, w) -> Math.min(w, 1));
            strengths.put(artist, weights);
            lineage.put(artist, weights.keySet());
          }
        });

        return new TrackCache.TasteProfileSnapshot(
            fromJsonMap(rs.getString("affinities_json"), MAP_DOUBLE_TYPE),
            fromJsonMap(rs.getString("genres_json"), MAP_DOUBLE_TYPE),
            fromJsonMap(rs.getString("dislikes_json"), MAP_LONG_TYPE),
            lineage,
            rs.getLong("last_sync"),
            playMass,
            spotifyMass,
            fromJsonMap(tsJson, MAP_LONG_TYPE),
            exploreRatio, strengths);
      }
    } catch (SQLException e) {
      throw new IllegalStateException("Could not read player taste profile", e);
    }
  }

  public List<PlayerTasteProfile.FatigueEntry> getRecentFatigueHistory(
      UUID playerUuid, int limit, long maxAgeMs) {
    if (playerUuid == null) return new ArrayList<>();
    long cutoff = System.currentTimeMillis() - maxAgeMs;
    String sql =
        "SELECT ph.track_id, COALESCE(t.artist, 'unknown') AS artist, COALESCE(t.title, '') AS"
            + " title, ph.played_at FROM player_history ph LEFT JOIN tracks t ON ph.track_id ="
            + " t.id WHERE ph.player_uuid = ? AND ph.played_at > ? "
            + " AND COALESCE(ph.outcome,'') != 'LIKE_ONLY' ORDER BY ph.played_at DESC, ph.row_id DESC"
            + " LIMIT ?";
    return pool.queryList(
        sql,
        ps -> {
          ps.setString(1, playerUuid.toString());
          ps.setLong(2, cutoff);
          ps.setInt(3, limit);
        },
        rs ->
            new PlayerTasteProfile.FatigueEntry(
                nonNull(rs.getString("track_id"), ""),
                nonNull(rs.getString("artist"), "unknown"),
                nonNull(rs.getString("title"), ""),
                rs.getLong("played_at")),
        logger,
        "[VibesInDev] Error loading fatigue history").reversed();
  }

  // =======================================================
  // ARTIST GENRE CACHE (Phase 2.1)
  // =======================================================

  public TrackCache.CachedArtistGenres getCachedArtistGenres(String artistNorm) {
    if (artistNorm == null || artistNorm.isBlank()) return null;
    String sql = "SELECT genres_json, source, fetched_at FROM artist_genres WHERE artist_norm = ?";
    return pool.query(
        sql,
        ps -> ps.setString(1, normalizeArtist(artistNorm)),
        rs -> {
          if (!rs.next()) {
            return null;
          }
          String json = rs.getString("genres_json");
          List<String> list =
              (json != null && !json.isBlank())
                  ? GSON.fromJson(json, LIST_STRING_TYPE)
                  : Collections.emptyList();
          return new TrackCache.CachedArtistGenres(
              list != null ? list : Collections.emptyList(),
              rs.getString("source"),
              rs.getLong("fetched_at"));
        },
        null,
        logger,
        "[VibesInDev] Error reading artist_genres");
  }

  public void saveArtistGenres(String artistNorm, List<String> genres, String source) {
    if (artistNorm == null || artistNorm.isBlank()) return;
    String sql =
        "INSERT INTO artist_genres (artist_norm, genres_json, source, fetched_at) VALUES (?, ?, ?,"
            + " ?) ON CONFLICT(artist_norm) DO UPDATE SET genres_json = excluded.genres_json,"
            + " source = excluded.source, fetched_at = excluded.fetched_at";
    pool.update(
        sql,
        ps -> {
          ps.setString(1, normalizeArtist(artistNorm));
          ps.setString(2, GSON.toJson(genres != null ? genres : Collections.emptyList()));
          ps.setString(3, nonNull(source, "UNKNOWN"));
          ps.setLong(4, System.currentTimeMillis());
        },
        logger,
        "[VibesInDev] Error saving artist_genres");
  }

  // =======================================================
  // ARTIST RELATIONS / DATA-DRIVEN LINEAGE (Phase 4.1)
  // =======================================================

  public void saveArtistRelation(
      String aNorm, String bNorm, String kind, double weight, String source) {
    if (aNorm == null || bNorm == null || aNorm.isBlank() || bNorm.isBlank()) return;
    long now = System.currentTimeMillis();
    pool.update(
        UPSERT_ARTIST_RELATION_SQL,
        ps -> bindArtistRelation(ps, aNorm, bNorm, kind, weight, source, now),
        logger,
        "[VibesInDev] Error saving artist_relation");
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
    return pool.query(
        sql,
        ps -> ps.setString(1, normalizeArtist(artistNorm)),
        rs -> {
          Map<String, Double> map = new HashMap<>();
          while (rs.next()) {
            map.put(rs.getString("b_norm"), rs.getDouble("weight"));
          }
          return map;
        },
        new HashMap<>(),
        logger,
        "[VibesInDev] Error reading artist_relations");
  }

  public List<TrackCache.ArtistRelation> getAllArtistRelations() {
    String sql = "SELECT a_norm, b_norm, kind, weight, source, fetched_at FROM artist_relations";
    return pool.queryList(
        sql,
        null,
        rs ->
            new TrackCache.ArtistRelation(
                rs.getString("a_norm"),
                rs.getString("b_norm"),
                rs.getString("kind"),
                rs.getDouble("weight"),
                rs.getString("source"),
                rs.getLong("fetched_at")),
        logger,
        "[VibesInDev] Error reading all artist_relations");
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
    asyncTasks.submitSerial(
        () -> {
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

          try {
            pool.inTransaction(
                conn -> {
                  try (PreparedStatement ps = conn.prepareStatement(insertImpression)) {
                    ps.setString(1, impressionId);
                    ps.setLong(2, ts);
                    ps.setString(3, playerUuid != null ? playerUuid.toString() : "");
                    ps.setString(4, partyUuid != null ? partyUuid.toString() : null);
                    ps.setString(5, seedTrackId);
                    ps.setString(6, nonNull(engineVersion, "v1"));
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
                        setNullableDouble(ps, 7, c.learnedScore());
                        ps.setDouble(8, c.selectionProbability());
                        ps.setInt(9, c.selected() ? 1 : 0);
                        ps.setString(10, c.featuresJson());
                        ps.addBatch();
                      }
                      ps.executeBatch();
                    }
                  }
                });
          } catch (SQLException e) {
            if (!pool.isClosed()) {
              logWarning("[VibesInDev] Error logging recommendation telemetry: " + e.getMessage());
            }
          }
        });
  }

  public void updateRecImpressionOutcome(String impressionId, double completion, String outcome) {
    if (impressionId == null || impressionId.isBlank() || pool.isClosed()) return;
    asyncTasks.submitSerial(
        () ->
            pool.update(
                "UPDATE rec_impressions SET completion = ?, outcome = ? WHERE impression_id = ?",
                ps -> {
                  ps.setDouble(1, completion);
                  ps.setString(2, outcome);
                  ps.setString(3, impressionId);
                },
                logger,
                "[VibesInDev] Error updating recommendation outcome"));
  }

  public void pruneRecTelemetry(int retentionDays) {
    if (retentionDays <= 0 || pool.isClosed()) return;
    asyncTasks.submitSerial(
        () -> {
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
            try (PreparedStatement ps = conn.prepareStatement(deleteCand)) {
              ps.executeUpdate();
            }
          } catch (SQLException e) {
            if (!pool.isClosed()) {
              logWarning("[VibesInDev] Error pruning recommendation telemetry: " + e.getMessage());
            }
          }
        });
  }

  public List<TrackCache.TrainingSample> getLabeledTrainingSamples(int windowDays, int limit) {
    if (limit <= 0) {
      return new ArrayList<>();
    }
    long cutoff = System.currentTimeMillis() - (Math.max(1, windowDays) * 86_400_000L);
    String sql =
        "SELECT c.features_json, c.selection_probability, COALESCE(i.completion, 0.0) AS"
            + " completion, i.outcome FROM rec_candidates c JOIN rec_impressions i ON"
            + " c.impression_id = i.impression_id WHERE c.selected = 1"
            + " AND (i.outcome IN ('COMPLETED','SKIPPED_EARLY')"
            + " OR (i.outcome = 'SKIPPED_LATE' AND i.completion < 0.50))"
            + " AND i.ts >= ? ORDER BY i.ts DESC LIMIT ?";
    return pool.queryList(
        sql,
        ps -> {
          ps.setLong(1, cutoff);
          ps.setInt(2, limit);
        },
        rs ->
            new TrackCache.TrainingSample(
                rs.getString("features_json"),
                rs.getDouble("selection_probability"),
                rs.getDouble("completion"),
                rs.getString("outcome")),
        logger,
        "[VibesInDev] Error querying labeled training samples");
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
          if ("v2".equalsIgnoreCase(rs.getString("engine_version"))) v2++;
          else v1++;
          String partyUuid = rs.getString("party_uuid");
          if (partyUuid != null && !partyUuid.isBlank()) party++;
          else solo++;

          String mode = rs.getString("effective_mode");
          if (mode != null) modeCounts.merge(mode, 1, Integer::sum);

          relaxationLevels.merge("L" + rs.getInt("relaxation_level"), 1, Integer::sum);
          latencies.add(rs.getLong("latency_ms"));

          String outcome = rs.getString("outcome");
          if ("COMPLETED".equalsIgnoreCase(outcome)) completed++;
          else if ("SKIPPED_EARLY".equalsIgnoreCase(outcome)) earlySkip++;
          else if ("SKIPPED_LATE".equalsIgnoreCase(outcome)) lateSkip++;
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
        ps.setString(4, nonNull(t.title(), ""));
        ps.setString(5, nonNull(t.artist(), ""));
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
    if (playerUuid == null) return new ArrayList<>();
    String sql =
        "SELECT track_id, title, artist, duration_s, source FROM player_spotify_tracks "
            + "WHERE player_uuid = ? ORDER BY synced_at DESC LIMIT ?";
    return pool.queryList(
        sql,
        ps -> {
          ps.setString(1, playerUuid.toString());
          ps.setInt(2, limit);
        },
        rs -> {
          String title = rs.getString("title");
          String artist = rs.getString("artist");
          long dur = rs.getLong("duration_s");
          return new Track(
              rs.getString("track_id"),
              title,
              artist,
              dur,
              "spotify-lazy:" + artist + " - " + title + "::" + dur);
        },
        logger,
        "[VibesInDev] Failed to get player Spotify tracks");
  }

  public List<Track> getLikedTracksForPlayer(UUID playerUuid, int limit) {
    if (playerUuid == null) return new ArrayList<>();
    String sql =
        "SELECT ph.track_id AS id, COALESCE(t.title, ph.track_id) AS title, COALESCE(t.artist,"
            + " 'Unknown') AS artist, COALESCE(t.duration, 0) AS duration, COALESCE(t.source,"
            + " '') AS source FROM player_history ph LEFT JOIN tracks t ON ph.track_id = t.id "
            + "WHERE ph.player_uuid = ? AND ph.liked = 1 "
            + "GROUP BY ph.track_id "
            + "ORDER BY MAX(ph.played_at) DESC LIMIT ?";
    return pool.queryList(
        sql,
        ps -> {
          ps.setString(1, playerUuid.toString());
          ps.setInt(2, limit);
        },
        SqliteConnectionPool::readTrack,
        logger,
        "[VibesInDev] Failed to get liked tracks for player");
  }

  public List<Track> getTopPlayedTracksForPlayer(UUID playerUuid, int limit, long maxAgeMs) {
    if (playerUuid == null) return new ArrayList<>();
    long cutoff = System.currentTimeMillis() - maxAgeMs;
    String sql =
        "SELECT ph.track_id AS id, COALESCE(t.title, ph.track_id) AS title, COALESCE(t.artist,"
            + " 'Unknown') AS artist, COALESCE(t.duration, 0) AS duration, COALESCE(t.source,"
            + " '') AS source, COUNT(*) as play_count FROM player_history ph LEFT JOIN tracks t ON"
            + " ph.track_id = t.id WHERE ph.player_uuid = ? AND ph.played_at > ? AND " + PLAYED + " "
            + "GROUP BY ph.track_id "
            + "ORDER BY play_count DESC, MAX(ph.played_at) DESC LIMIT ?";
    return pool.queryList(
        sql,
        ps -> {
          ps.setString(1, playerUuid.toString());
          ps.setLong(2, cutoff);
          ps.setInt(3, limit);
        },
        SqliteConnectionPool::readTrack,
        logger,
        "[VibesInDev] Failed to get top played tracks for player");
  }
}
