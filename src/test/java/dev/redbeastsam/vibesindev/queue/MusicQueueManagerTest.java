package dev.redbeastsam.vibesindev.queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.List;
import java.util.UUID;
import org.bukkit.configuration.file.FileConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class MusicQueueManagerTest {
  @Mock private VibesInDevPlugin plugin;
  @Mock private FileConfiguration config;

  private MusicQueueManager queueManager;
  private final UUID playerId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    lenient().when(plugin.getConfig()).thenReturn(config);
    lenient().when(config.getInt("limits.max-queue-size", 100)).thenReturn(100);
    queueManager = new MusicQueueManager(plugin);
  }

  @Test
  void testShuffleInsertPreservesHeadAndClearResetsModes() {
    Track head = new Track("1", "Song 1", "Artist", 100L, "url1");
    queueManager.enqueue(playerId, head);
    queueManager.setShuffle(playerId, true);
    queueManager.setRepeatMode(playerId, RepeatMode.QUEUE);

    for (int i = 2; i <= 10; i++) {
      queueManager.enqueue(playerId, new Track("" + i, "Song " + i, "Artist", 100L, "url" + i));
    }

    List<Track> listed = queueManager.list(playerId);
    assertEquals(10, listed.size());
    assertEquals(head, listed.get(0));

    queueManager.clear(playerId);
    assertFalse(queueManager.isShuffle(playerId));
    assertEquals(RepeatMode.OFF, queueManager.getRepeatMode(playerId));
    assertTrue(queueManager.list(playerId).isEmpty());
  }

  @Test
  void testAdvanceHandlesRepeatModes() {
    Track t1 = new Track("1", "Song 1", "Artist", 100L, "url1");
    Track t2 = new Track("2", "Song 2", "Artist", 100L, "url2");

    queueManager.enqueue(playerId, t2);
    queueManager.setRepeatMode(playerId, RepeatMode.TRACK);
    assertEquals(t1, queueManager.advance(playerId, t1, true));

    queueManager.setRepeatMode(playerId, RepeatMode.QUEUE);
    Track next = queueManager.advance(playerId, t1, true);
    assertEquals(t2, next);
    assertEquals(List.of(t1), queueManager.list(playerId));
  }
}
