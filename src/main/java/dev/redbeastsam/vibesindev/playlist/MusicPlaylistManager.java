package dev.redbeastsam.vibesindev.playlist;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

public final class MusicPlaylistManager {
  private final VibesInDevPlugin plugin;
  private final File legacyFile;

  // UUID -> (playlistName lowercase -> CustomPlaylist)
  private final Map<UUID, Map<String, CustomPlaylist>> playlists = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<UUID, CompletableFuture<Void>> dbChains =
      new ConcurrentHashMap<>();
  private final ExecutorService dbExecutor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "VibesInDev-PlaylistDB");
            t.setDaemon(true);
            return t;
          });
  private volatile boolean shuttingDown = false;

  public record CustomPlaylist(String name, long createdAt, List<Track> tracks) {}

  public MusicPlaylistManager(VibesInDevPlugin plugin) {
    this.plugin = plugin;
    this.legacyFile = new File(plugin.getDataFolder(), "playlists.yml");
    initTables();
    load();
    migrateLegacyYamlIfPresent();
  }

  private void initTables() {
    if (plugin.cache() == null) {
      return;
    }
    try (Connection conn = plugin.cache().getConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS user_playlists ("
              + "player_uuid TEXT NOT NULL, "
              + "playlist_key TEXT NOT NULL, "
              + "name TEXT NOT NULL, "
              + "created_at INTEGER NOT NULL, "
              + "PRIMARY KEY (player_uuid, playlist_key)"
              + ")");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS playlist_tracks ("
              + "player_uuid TEXT NOT NULL, "
              + "playlist_key TEXT NOT NULL, "
              + "position INTEGER NOT NULL, "
              + "track_id TEXT NOT NULL, "
              + "title TEXT NOT NULL, "
              + "artist TEXT NOT NULL, "
              + "duration INTEGER NOT NULL, "
              + "source_url TEXT, "
              + "PRIMARY KEY (player_uuid, playlist_key, position), "
              + "FOREIGN KEY (player_uuid, playlist_key) "
              + "REFERENCES user_playlists(player_uuid, playlist_key) ON DELETE CASCADE"
              + ")");
      stmt.execute(
          "CREATE INDEX IF NOT EXISTS idx_playlist_tracks_lookup "
              + "ON playlist_tracks(player_uuid, playlist_key, position)");
    } catch (SQLException e) {
      plugin.getLogger().severe("Failed to initialize playlist tables: " + e.getMessage());
    }
  }

  public synchronized void load() {
    playlists.clear();
    if (plugin.cache() == null) {
      return;
    }

    try (Connection conn = plugin.cache().getConnection()) {
      try (PreparedStatement ps =
              conn.prepareStatement(
                  "SELECT player_uuid, playlist_key, name, created_at FROM user_playlists");
          ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          try {
            UUID uuid = UUID.fromString(rs.getString("player_uuid"));
            String key = rs.getString("playlist_key");
            String name = rs.getString("name");
            long createdAt = rs.getLong("created_at");
            playlists
                .computeIfAbsent(uuid, k -> new ConcurrentHashMap<>())
                .put(key, new CustomPlaylist(name, createdAt, new ArrayList<>()));
          } catch (IllegalArgumentException ignored) {
          }
        }
      }

      try (PreparedStatement ps =
              conn.prepareStatement(
                  "SELECT player_uuid, playlist_key, track_id, title, artist, duration, source_url "
                      + "FROM playlist_tracks ORDER BY player_uuid, playlist_key, position ASC");
          ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          try {
            UUID uuid = UUID.fromString(rs.getString("player_uuid"));
            String key = rs.getString("playlist_key");
            Map<String, CustomPlaylist> userMap = playlists.get(uuid);
            if (userMap == null) continue;
            CustomPlaylist pl = userMap.get(key);
            if (pl == null) continue;
            pl.tracks()
                .add(
                    new Track(
                        rs.getString("track_id"),
                        rs.getString("title"),
                        rs.getString("artist"),
                        rs.getLong("duration"),
                        rs.getString("source_url")));
          } catch (IllegalArgumentException ignored) {
          }
        }
      }
    } catch (SQLException e) {
      plugin.getLogger().severe("Failed to load playlists from SQLite: " + e.getMessage());
    }
  }

  private void migrateLegacyYamlIfPresent() {
    if (!legacyFile.exists()) {
      return;
    }

    YamlConfiguration config = YamlConfiguration.loadConfiguration(legacyFile);
    int migratedCount = 0;

    for (String uuidStr : config.getKeys(false)) {
      try {
        UUID uuid = UUID.fromString(uuidStr);
        ConfigurationSection userSec = config.getConfigurationSection(uuidStr);
        if (userSec == null) continue;

        Map<String, CustomPlaylist> userMap =
            playlists.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>());
        for (String plKey : userSec.getKeys(false)) {
          ConfigurationSection plSec = userSec.getConfigurationSection(plKey);
          if (plSec == null) continue;

          String name = plSec.getString("name");
          if (name == null || name.isBlank()) {
            name = plKey;
          }
          long createdAt = plSec.getLong("created-at", System.currentTimeMillis());
          List<Track> tracks = new ArrayList<>();

          List<Map<?, ?>> trackList = plSec.getMapList("tracks");
          for (Map<?, ?> map : trackList) {
            if (map == null) {
              continue;
            }
            String id = extractOptionalString(map, "id");
            if (id == null) {
              continue;
            }
            String title = extractOptionalString(map, "title");
            if (title == null) {
              title = "Unknown Title";
            }
            String artist = extractOptionalString(map, "artist");
            if (artist == null) {
              artist = "Unknown Artist";
            }
            Object durObj = map.get("duration");
            long duration = (durObj instanceof Number num) ? Math.max(0L, num.longValue()) : 0L;
            String url = extractOptionalString(map, "url");
            tracks.add(new Track(id, title, artist, duration, url));
          }

          String key = plKey.toLowerCase(Locale.ROOT);
          CustomPlaylist pl = new CustomPlaylist(name, createdAt, tracks);
          userMap.putIfAbsent(key, pl);
          upsertPlaylistInDb(uuid, key, pl);
          migratedCount++;
        }
      } catch (Exception e) {
        plugin
            .getLogger()
            .warning("Error migrating playlist section " + uuidStr + ": " + e.getMessage());
      }
    }

    File backup = new File(legacyFile.getParentFile(), "playlists.yml.migrated");
    if (legacyFile.renameTo(backup)) {
      plugin
          .getLogger()
          .info(
              "Migrated "
                  + migratedCount
                  + " playlists from playlists.yml to SQLite (backup: playlists.yml.migrated).");
    }
  }

  private void upsertPlaylistInDb(UUID player, String key, CustomPlaylist playlist) {
    if (plugin.cache() == null) {
      return;
    }
    try (Connection conn = plugin.cache().getConnection()) {
      boolean oldAutoCommit = conn.getAutoCommit();
      conn.setAutoCommit(false);
      try {
        try (PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO user_playlists (player_uuid, playlist_key, name, created_at) "
                    + "VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT(player_uuid, playlist_key) DO UPDATE SET "
                    + "name = excluded.name, created_at = excluded.created_at")) {
          ps.setString(1, player.toString());
          ps.setString(2, key);
          ps.setString(3, playlist.name());
          ps.setLong(4, playlist.createdAt());
          ps.executeUpdate();
        }

        try (PreparedStatement del =
            conn.prepareStatement(
                "DELETE FROM playlist_tracks WHERE player_uuid = ? AND playlist_key = ?")) {
          del.setString(1, player.toString());
          del.setString(2, key);
          del.executeUpdate();
        }

        List<Track> tracks = playlist.tracks();
        if (!tracks.isEmpty()) {
          try (PreparedStatement ins =
              conn.prepareStatement(
                  "INSERT INTO playlist_tracks "
                      + "(player_uuid, playlist_key, position, track_id, title, artist, duration, source_url) "
                      + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            for (int i = 0; i < tracks.size(); i++) {
              Track t = tracks.get(i);
              ins.setString(1, player.toString());
              ins.setString(2, key);
              ins.setInt(3, i);
              ins.setString(4, t.id());
              ins.setString(5, t.title());
              ins.setString(6, t.artist());
              ins.setLong(7, t.durationSeconds());
              ins.setString(8, t.sourceUrl());
              ins.addBatch();
            }
            ins.executeBatch();
          }
        }

        conn.commit();
      } catch (SQLException e) {
        conn.rollback();
        throw e;
      } finally {
        conn.setAutoCommit(oldAutoCommit);
      }
    } catch (SQLException e) {
      plugin.getLogger().severe("Failed to save playlist '" + playlist.name() + "': " + e.getMessage());
    }
  }

  private void deletePlaylistInDb(UUID player, String key) {
    if (plugin.cache() == null) {
      return;
    }
    try (Connection conn = plugin.cache().getConnection();
        PreparedStatement ps =
            conn.prepareStatement(
                "DELETE FROM user_playlists WHERE player_uuid = ? AND playlist_key = ?")) {
      ps.setString(1, player.toString());
      ps.setString(2, key);
      ps.executeUpdate();
    } catch (SQLException e) {
      plugin.getLogger().severe("Failed to delete playlist '" + key + "': " + e.getMessage());
    }
  }

  public synchronized void save() {
    for (Map.Entry<UUID, Map<String, CustomPlaylist>> userEntry : playlists.entrySet()) {
      for (Map.Entry<String, CustomPlaylist> plEntry : userEntry.getValue().entrySet()) {
        upsertPlaylistInDb(userEntry.getKey(), plEntry.getKey(), plEntry.getValue());
      }
    }
  }

  public boolean savePlaylist(UUID player, String name, List<Track> tracks) {
    if (player == null || name == null || name.isBlank() || tracks == null || tracks.isEmpty()) {
      return false;
    }

    Map<String, CustomPlaylist> userMap =
        playlists.computeIfAbsent(player, k -> new ConcurrentHashMap<>());
    String key = name.toLowerCase(Locale.ROOT).trim();
    CustomPlaylist pl =
        new CustomPlaylist(name.trim(), System.currentTimeMillis(), new ArrayList<>(tracks));
    userMap.put(key, pl);
    if (plugin.recommendations() != null) {
      for (Track t : tracks) {
        plugin.recommendations().recordPlaylistAdd(player, t);
      }
    }
    enqueueDbTask(player, () -> upsertPlaylistInDb(player, key, pl));
    return true;
  }

  public CustomPlaylist getPlaylist(UUID player, String name) {
    if (player == null || name == null) return null;
    Map<String, CustomPlaylist> userMap = playlists.get(player);
    if (userMap == null) return null;
    return userMap.get(name.toLowerCase(Locale.ROOT).trim());
  }

  public Map<String, CustomPlaylist> getPlaylists(UUID player) {
    if (player == null) return Collections.emptyMap();
    Map<String, CustomPlaylist> userMap = playlists.get(player);
    if (userMap == null) return Collections.emptyMap();
    return Collections.unmodifiableMap(userMap);
  }

  public List<String> getPlaylistNames(UUID player) {
    if (player == null) return Collections.emptyList();
    Map<String, CustomPlaylist> userMap = playlists.get(player);
    if (userMap == null) return Collections.emptyList();
    List<String> list = new ArrayList<>();
    for (CustomPlaylist pl : userMap.values()) {
      list.add(pl.name());
    }
    Collections.sort(list);
    return list;
  }

  public boolean deletePlaylist(UUID player, String name) {
    if (player == null || name == null) return false;
    Map<String, CustomPlaylist> userMap = playlists.get(player);
    if (userMap == null) return false;

    String key = name.toLowerCase(Locale.ROOT).trim();
    CustomPlaylist removed = userMap.remove(key);
    if (removed != null) {
      enqueueDbTask(player, () -> deletePlaylistInDb(player, key));
      return true;
    }
    return false;
  }

  public String formatTotalDuration(List<Track> tracks) {
    long totalSeconds = 0;
    for (Track t : tracks) {
      totalSeconds += t.durationSeconds();
    }
    long h = totalSeconds / 3600;
    long m = (totalSeconds % 3600) / 60;
    long s = totalSeconds % 60;
    if (h > 0) {
      return String.format("%d:%02d:%02d", h, m, s);
    } else {
      return String.format("%02d:%02d", m, s);
    }
  }

  public void shutdown() {
    shuttingDown = true;
    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (!dbChains.isEmpty()) {
      List<CompletableFuture<Void>> active = new ArrayList<>();
      for (CompletableFuture<Void> f : dbChains.values()) {
        if (f != null && !f.isDone()) {
          active.add(f);
        }
      }
      if (active.isEmpty()) {
        break;
      }
      long remainingNanos = deadlineNanos - System.nanoTime();
      if (remainingNanos <= 0L) {
        break;
      }
      try {
        CompletableFuture.allOf(active.toArray(new CompletableFuture<?>[0]))
            .get(remainingNanos, TimeUnit.NANOSECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      } catch (Exception ignored) {
        break;
      }
    }
    dbExecutor.shutdown();
    try {
      long remainingNanos =
          Math.max(TimeUnit.MILLISECONDS.toNanos(100), deadlineNanos - System.nanoTime());
      if (!dbExecutor.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS)) {
        dbExecutor.shutdownNow();
      }
    } catch (InterruptedException e) {
      dbExecutor.shutdownNow();
      Thread.currentThread().interrupt();
    }
    dbChains.clear();
  }

  private void enqueueDbTask(UUID player, Runnable task) {
    if (player == null || shuttingDown) {
      return;
    }
    CompletableFuture<Void> created =
        dbChains.compute(
            player,
            (uuid, prev) -> {
              CompletableFuture<Void> base =
                  (prev != null) ? prev : CompletableFuture.completedFuture(null);
              return base.handle((ignored, ex) -> null)
                  .thenRunAsync(
                      () -> {
                        try {
                          task.run();
                        } catch (Throwable t) {
                          if (plugin.getLogger() != null) {
                            plugin
                                .getLogger()
                                .warning("Playlist DB task failed: " + t.getMessage());
                          }
                        }
                      },
                      dbExecutor);
            });
    created.whenComplete((ignored, ex) -> dbChains.remove(player, created));
  }

  private static String extractOptionalString(Map<?, ?> map, String key) {
    if (map == null || key == null) {
      return null;
    }
    Object val = map.get(key);
    if (val == null) {
      return null;
    }
    String str = val.toString().trim();
    return str.isEmpty() ? null : str;
  }
}
