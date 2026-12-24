package dev.redbeastsam.vibesindev.playlist;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.playlist.MusicPlaylistManager.CustomPlaylist;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.configuration.file.FileConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MusicPlaylistManagerTest {

  private static VibesInDevPlugin mockPlugin(Path tempDir) {
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    when(plugin.getDataFolder()).thenReturn(tempDir.toFile());
    when(plugin.getLogger()).thenReturn(Logger.getLogger("MusicPlaylistManagerTest"));

    FileConfiguration config = mock(FileConfiguration.class);
    when(config.getBoolean("cache.enabled", true)).thenReturn(true);
    when(config.getString("cache.directory", "cache")).thenReturn("cache");
    when(config.getString("cache.raw-directory", "raw")).thenReturn("raw");
    when(config.getBoolean("cache.cleanup-enabled", true)).thenReturn(true);
    when(config.getDouble("cache.max-size-gb", 20.0)).thenReturn(20.0);
    when(config.getInt("playback.history-limit", 50)).thenReturn(50);
    when(plugin.getConfig()).thenReturn(config);
    return plugin;
  }

  @Test
  void saveDeleteSaveSerializesDbOperationsInOrder(@TempDir Path tempDir) {
    VibesInDevPlugin plugin = mockPlugin(tempDir);
    UUID player = UUID.randomUUID();
    Track t1 = new Track("trk_1", "First Song", "Artist A", 120L, "https://example.com/1");
    Track t2 = new Track("trk_2", "Second Song", "Artist B", 180L, "https://example.com/2");
    Track t3 = new Track("trk_3", "Third Song", "Artist C", 210L, "https://example.com/3");

    try (TrackCache cache = new TrackCache(plugin)) {
      when(plugin.cache()).thenReturn(cache);

      MusicPlaylistManager manager = new MusicPlaylistManager(plugin);
      try {
        for (int i = 0; i < 10; i++) {
          assertTrue(manager.savePlaylist(player, "Mix", List.of(t1)));
          assertTrue(manager.deletePlaylist(player, "Mix"));
          assertTrue(manager.savePlaylist(player, "Mix", List.of(t2, t3)));
        }

        assertTrue(manager.savePlaylist(player, "Ephemeral", List.of(t1)));
        assertTrue(manager.deletePlaylist(player, "Ephemeral"));
      } finally {
        manager.shutdown();
      }

      // Reload from SQLite in a fresh manager to verify final persisted state matches call order
      MusicPlaylistManager reloaded = new MusicPlaylistManager(plugin);
      try {
        CustomPlaylist mix = reloaded.getPlaylist(player, "Mix");
        assertNotNull(mix);
        assertEquals("Mix", mix.name());
        assertEquals(List.of(t2, t3), mix.tracks());
        assertNull(reloaded.getPlaylist(player, "Ephemeral"));
      } finally {
        reloaded.shutdown();
      }
    }
  }

  @Test
  void shutdownFlushesPendingWritesBeforeCacheCloses(@TempDir Path tempDir) {
    VibesInDevPlugin plugin = mockPlugin(tempDir);
    UUID player = UUID.randomUUID();

    TrackCache cache = new TrackCache(plugin);
    when(plugin.cache()).thenReturn(cache);
    MusicPlaylistManager manager = new MusicPlaylistManager(plugin);
    try {
      for (int i = 0; i < 20; i++) {
        Track track =
            new Track("flush_" + i, "Song " + i, "Artist " + i, 150L + i, "https://example.com/" + i);
        assertTrue(manager.savePlaylist(player, "Playlist_" + i, List.of(track)));
      }
    } finally {
      manager.shutdown();
      cache.shutdown();
    }

    try (TrackCache reopenedCache = new TrackCache(plugin)) {
      when(plugin.cache()).thenReturn(reopenedCache);
      MusicPlaylistManager reloaded = new MusicPlaylistManager(plugin);
      try {
        assertEquals(20, reloaded.getPlaylists(player).size());
        for (int i = 0; i < 20; i++) {
          CustomPlaylist pl = reloaded.getPlaylist(player, "Playlist_" + i);
          assertNotNull(pl, "Expected Playlist_" + i + " to be flushed before cache shutdown");
          assertEquals(1, pl.tracks().size());
          assertEquals("flush_" + i, pl.tracks().get(0).id());
        }
      } finally {
        reloaded.shutdown();
      }
    }
  }

  @Test
  void migrateLegacyYamlIfPresentSkipsMalformedEntriesWithoutLiteralNullStrings(
      @TempDir Path tempDir) throws Exception {
    UUID player = UUID.randomUUID();
    String yaml =
        player
            + ":\n"
            + "  favorites:\n"
            + "    name: Favorites\n"
            + "    created-at: 1700000000000\n"
            + "    tracks:\n"
            + "      - id: trk_valid\n"
            + "        title: Valid Song\n"
            + "        artist: Valid Artist\n"
            + "        duration: 200\n"
            + "        url: https://example.com/valid\n"
            + "      - title: Missing Id Song\n"
            + "        artist: Some Artist\n"
            + "        duration: 90\n"
            + "      - id: trk_missing_meta\n";

    Path legacyYaml = tempDir.resolve("playlists.yml");
    Files.writeString(legacyYaml, yaml, StandardCharsets.UTF_8);

    VibesInDevPlugin plugin = mockPlugin(tempDir);
    try (TrackCache cache = new TrackCache(plugin)) {
      when(plugin.cache()).thenReturn(cache);

      MusicPlaylistManager manager = new MusicPlaylistManager(plugin);
      manager.shutdown();

      assertFalse(Files.exists(legacyYaml));
      assertTrue(Files.exists(tempDir.resolve("playlists.yml.migrated")));

      MusicPlaylistManager reloaded = new MusicPlaylistManager(plugin);
      try {
        CustomPlaylist favorites = reloaded.getPlaylist(player, "Favorites");
        assertNotNull(favorites);
        assertEquals(2, favorites.tracks().size());

        Track first = favorites.tracks().get(0);
        assertEquals("trk_valid", first.id());
        assertEquals("Valid Song", first.title());
        assertEquals("Valid Artist", first.artist());
        assertEquals(200L, first.durationSeconds());
        assertEquals("https://example.com/valid", first.sourceUrl());

        Track second = favorites.tracks().get(1);
        assertEquals("trk_missing_meta", second.id());
        assertNotNull(second.title());
        assertNotNull(second.artist());
        assertNotEquals("null", second.title());
        assertNotEquals("null", second.artist());
        assertEquals(0L, second.durationSeconds());
        assertNull(second.sourceUrl());
      } finally {
        reloaded.shutdown();
      }
    }
  }

  @Test
  void resavingOnlyRewardsNewDistinctSongsOnce(@TempDir Path dir) {
    var plugin = mockPlugin(dir);
    var recs = mock(dev.redbeastsam.vibesindev.recommendation.RecommendationManager.class);
    when(plugin.recommendations()).thenReturn(recs);
    UUID player = UUID.randomUUID();
    Track first = new Track("a", "First", "A", 120, "url");
    Track second = new Track("b", "Second", "B", 120, "url");
    try (TrackCache cache = new TrackCache(plugin)) {
      when(plugin.cache()).thenReturn(cache);
      var manager = new MusicPlaylistManager(plugin);
      try {
        manager.savePlaylist(player, "Mix", List.of(first, first));
        manager.savePlaylist(player, "Mix", List.of(first));
        manager.savePlaylist(player, "Mix", List.of(first, second));
        org.mockito.Mockito.verify(recs).recordPlaylistAdds(player, List.of(first));
        org.mockito.Mockito.verify(recs).recordPlaylistAdds(player, List.of(second));
        org.mockito.Mockito.verifyNoMoreInteractions(recs);
      } finally {
        manager.shutdown();
      }
    }
  }
}
