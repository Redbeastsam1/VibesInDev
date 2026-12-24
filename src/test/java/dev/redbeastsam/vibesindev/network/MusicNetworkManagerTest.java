package dev.redbeastsam.vibesindev.network;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.metrics.MetricsManager;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.playback.MusicPlaybackManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.messaging.Messenger;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class MusicNetworkManagerTest {
  @TempDir Path tempDir;

  @Mock private VibesInDevPlugin plugin;
  @Mock private Server server;
  @Mock private Player player;
  @Mock private MetricsManager metricsManager;
  @Mock private Messenger messenger;
  @Mock private BukkitScheduler scheduler;

  private MusicNetworkManager networkManager;
  private final UUID playerId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    lenient().when(plugin.getDataFolder()).thenReturn(tempDir.toFile());
    lenient().when(plugin.getServer()).thenReturn(server);
    lenient().when(plugin.metrics()).thenReturn(metricsManager);
    lenient().when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
    lenient().when(server.getMessenger()).thenReturn(messenger);
    lenient().when(server.getScheduler()).thenReturn(scheduler);
    lenient().when(player.getUniqueId()).thenReturn(playerId);
    lenient().when(player.getName()).thenReturn("TestPlayer");

    networkManager = new MusicNetworkManager(plugin);
  }

  @Test
  void testSessionCreation_WhenStreamStarted_StateIsPlaying() throws IOException {
    TrackCache cache = mock(TrackCache.class);
    Path audioDir = tempDir.resolve("audio");
    Files.createDirectories(audioDir);
    Path audioFile = audioDir.resolve("dummy.ogg");
    Files.write(audioFile, new byte[1024]);

    when(plugin.cache()).thenReturn(cache);
    when(cache.audioDirectory()).thenReturn(audioDir);
    when(player.isOnline()).thenReturn(true);
    when(server.getPlayer(playerId)).thenReturn(player);

    networkManager.onPluginMessageReceived(
        MusicNetworkManager.CHANNEL,
        player,
        new byte[] {MusicNetworkManager.OP_HELLO, 0, 0, 0, 1});
    assertTrue(networkManager.isSupported(player));
    assertFalse(networkManager.isPlaying(player));

    Track track = new Track("id", "Title", "Artist", 100L, "");
    boolean started = networkManager.stream(player, track, audioFile);

    assertTrue(started);
    assertTrue(networkManager.isPlaying(player));
    assertFalse(networkManager.isPaused(player));
    verify(player, atLeastOnce())
        .sendPluginMessage(eq(plugin), eq(MusicNetworkManager.CHANNEL), any(byte[].class));

    networkManager.stop(player);
    assertFalse(networkManager.isPlaying(player));
  }

  @Test
  void testOpEndAndReconnectRejected_WhenHelloNotCompleted() {
    MusicPlaybackManager playback = mock(MusicPlaybackManager.class);
    networkManager.setPlaybackManager(playback);
    assertFalse(networkManager.isSupported(player));

    byte[] endPacket = new byte[17];
    endPacket[0] = MusicNetworkManager.OP_END;
    networkManager.onPluginMessageReceived(MusicNetworkManager.CHANNEL, player, endPacket);
    networkManager.onPluginMessageReceived(
        MusicNetworkManager.CHANNEL, player, new byte[] {MusicNetworkManager.OP_END});
    networkManager.onPluginMessageReceived(
        MusicNetworkManager.CHANNEL, player, new byte[] {MusicNetworkManager.OP_RECONNECT_QUERY});

    verifyNoInteractions(playback);
    verify(plugin, never()).parties();
    verify(scheduler, never()).runTask(any(), any(Runnable.class));
    verify(player, never()).sendPluginMessage(any(), any(), any());
  }

  @Test
  void testSetVolume_ClampsAndRejectsNonFinite() {
    when(player.isOnline()).thenReturn(true);

    assertEquals(1.0F, networkManager.setVolume(player, 2.5F));
    assertEquals(0.0F, networkManager.setVolume(player, -0.5F));
    assertEquals(0.5F, networkManager.setVolume(player, 0.5F));

    assertEquals(0.5F, networkManager.setVolume(player, Float.NaN));
    assertEquals(0.5F, networkManager.setVolume(player, Float.POSITIVE_INFINITY));
    assertEquals(0.5F, networkManager.setVolume(player, Float.NEGATIVE_INFINITY));
    assertEquals(0.5F, networkManager.getVolume(player));

    verify(player, times(3))
        .sendPluginMessage(eq(plugin), eq(MusicNetworkManager.CHANNEL), any(byte[].class));
  }

  @Test
  void testLoadSettings_SanitizesNonFiniteAndOutOfRangeVolumes() throws IOException {
    UUID highUuid = UUID.randomUUID();
    UUID lowUuid = UUID.randomUUID();
    UUID infUuid = UUID.randomUUID();
    String json =
        "{\n"
            + "  \"volumes\": {\n"
            + "    \"" + highUuid + "\": 2.5,\n"
            + "    \"" + lowUuid + "\": -0.25,\n"
            + "    \"" + infUuid + "\": -1e40\n"
            + "  }\n"
            + "}\n";
    Files.writeString(tempDir.resolve("player_settings.json"), json, StandardCharsets.UTF_8);

    MusicNetworkManager reloaded = new MusicNetworkManager(plugin);

    Player highPlayer = mock(Player.class);
    when(highPlayer.getUniqueId()).thenReturn(highUuid);
    Player lowPlayer = mock(Player.class);
    when(lowPlayer.getUniqueId()).thenReturn(lowUuid);
    Player infPlayer = mock(Player.class);
    when(infPlayer.getUniqueId()).thenReturn(infUuid);

    assertEquals(1.0F, reloaded.getVolume(highPlayer));
    assertEquals(0.0F, reloaded.getVolume(lowPlayer));
    assertEquals(1.0F, reloaded.getVolume(infPlayer));
  }

  @Test
  void testDisconnects_WhenPlayerQuits_MetricsIncrementedAndSessionCleaned() {
    // Arrange
    PlayerQuitEvent event = new PlayerQuitEvent(player, "Quit");

    // Act
    networkManager.onPlayerQuit(event);

    // Assert
    verify(plugin.metrics()).incrementDisconnects();
    assertFalse(networkManager.isPlaying(player));
    assertFalse(networkManager.isPaused(player));
  }

  @Test
  void testSessionState_StopClearsSession() {
    networkManager.stop(player);
    assertFalse(networkManager.isPlaying(player));
    assertFalse(networkManager.isPaused(player));
  }

  @Test
  void testDisconnects_InvokesQuitCleanupHooks() {
    dev.redbeastsam.vibesindev.playback.MusicPlaybackManager playback =
        mock(dev.redbeastsam.vibesindev.playback.MusicPlaybackManager.class);
    dev.redbeastsam.vibesindev.recommendation.RecommendationManager recommendations =
        mock(dev.redbeastsam.vibesindev.recommendation.RecommendationManager.class);
    dev.redbeastsam.vibesindev.gui.PlaylistsMenu playlistsMenu =
        mock(dev.redbeastsam.vibesindev.gui.PlaylistsMenu.class);
    when(plugin.recommendations()).thenReturn(recommendations);
    when(plugin.playlistsMenu()).thenReturn(playlistsMenu);
    networkManager.setPlaybackManager(playback);

    networkManager.onPlayerQuit(new PlayerQuitEvent(player, "Quit"));

    verify(playback).onPlayerQuit(playerId);
    verify(recommendations).onPlayerQuit(playerId);
    verify(playlistsMenu).onPlayerQuit(playerId);
  }

  @Test
  void seekChunkEstimateClampsAndAvoidsLongMultiplicationOverflow() {
    assertEquals(1000, MusicStreamer.requiredChunks(Long.MAX_VALUE, 180000, 4096000, 4096, 1000));
    assertEquals(548, MusicStreamer.requiredChunks(90000, 180000, 4096000, 4096, 1000));
    assertEquals(48, MusicStreamer.requiredChunks(0, 180000, 4096000, 4096, 1000));
  }
}
