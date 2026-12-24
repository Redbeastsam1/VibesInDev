package dev.redbeastsam.vibesindev.queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
  @Mock private TrackCache cache;

  private MusicQueueManager queueManager;
  private final UUID playerId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    lenient().when(plugin.getConfig()).thenReturn(config);
    lenient().when(plugin.cache()).thenReturn(cache);
    lenient().when(config.getInt("limits.max-queue-size", 100)).thenReturn(100);
    lenient().when(config.getInt("playback.history-limit", 50)).thenReturn(50);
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
    assertEquals(10, queueManager.size(playerId));
    assertEquals(head, listed.get(0));

    queueManager.clear(playerId);
    assertEquals(0, queueManager.size(playerId));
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

  @Test
  void testPeekNextMatchesAdvanceWhenShuffleEnabled() {
    for (int i = 1; i <= 15; i++) {
      queueManager.enqueue(playerId, new Track("" + i, "Song " + i, "Artist", 100L, "url" + i));
    }
    queueManager.setShuffle(playerId, true);
    for (int i = 16; i <= 20; i++) {
      queueManager.enqueue(playerId, new Track("" + i, "Song " + i, "Artist", 100L, "url" + i));
    }

    Track current = queueManager.advance(playerId, null, false);
    assertNotNull(current);

    int steps = 0;
    while (!queueManager.list(playerId).isEmpty()) {
      Track expected = queueManager.peekNext(playerId, current, true);
      Track actual = queueManager.advance(playerId, current, true);
      assertEquals(expected, actual);
      current = actual;
      steps++;
    }
    assertEquals(19, steps);

    // Also verify with RepeatMode.QUEUE + shuffle enabled
    for (int i = 1; i <= 5; i++) {
      queueManager.enqueue(playerId, new Track("r" + i, "Repeat " + i, "Artist", 100L, "rurl" + i));
    }
    queueManager.setRepeatMode(playerId, RepeatMode.QUEUE);
    current = queueManager.advance(playerId, null, false);
    for (int i = 0; i < 15; i++) {
      Track expected = queueManager.peekNext(playerId, current, true);
      Track actual = queueManager.advance(playerId, current, true);
      assertEquals(expected, actual);
      current = actual;
    }
  }

  @Test
  void testPreviousLoadsPersistedHistoryOnFreshSession() {
    Track t1 = new Track("1", "Oldest", "Artist", 100L, "url1");
    Track t2 = new Track("2", "Newest", "Artist", 100L, "url2");
    // loadHistory returns newest-first
    when(cache.loadHistory(playerId)).thenReturn(List.of(t2, t1));

    assertEquals(t2, queueManager.previous(playerId));
    assertEquals(t1, queueManager.previous(playerId));
    assertNull(queueManager.previous(playerId));

    verify(cache, times(1)).loadHistory(playerId);
  }

  @Test
  void testPreviousHandlesNullCacheSafely() {
    when(plugin.cache()).thenReturn(null);
    assertNull(queueManager.previous(playerId));
  }

  @Test
  void testClearResetsHistoryLoadedSoQuitAndRejoinReloadsHistory() {
    Track t1 = new Track("1", "Oldest", "Artist", 100L, "url1");
    Track t2 = new Track("2", "Newest", "Artist", 100L, "url2");
    when(cache.loadHistory(playerId)).thenReturn(List.of(t2, t1));

    assertEquals(List.of(t1, t2), queueManager.history(playerId));
    assertEquals(t2, queueManager.previous(playerId));

    // Simulate quit and rejoin in the same server session
    queueManager.clear(playerId);
    assertEquals(List.of(t1, t2), queueManager.history(playerId));

    // Simulate second quit and rejoin followed immediately by /previous
    queueManager.clear(playerId);
    assertEquals(t2, queueManager.previous(playerId));

    verify(cache, times(3)).loadHistory(playerId);
  }

  @Test
  void testConcurrentEnqueueAndAdvanceDoesNotLoseTracks() throws Exception {
    int totalTracks = 500;
    when(config.getInt("limits.max-queue-size", 100)).thenReturn(1000);

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch startLatch = new CountDownLatch(1);
      AtomicBoolean producerDone = new AtomicBoolean(false);

      Future<?> producer =
          executor.submit(
              () -> {
                startLatch.await();
                for (int i = 0; i < totalTracks; i++) {
                  queueManager.enqueue(
                      playerId, new Track("t" + i, "Track " + i, "Artist", 100L, "url" + i));
                }
                producerDone.set(true);
                return null;
              });

      Future<List<Track>> consumer =
          executor.submit(
              () -> {
                startLatch.await();
                List<Track> consumed = new ArrayList<>(totalTracks);
                while (!producerDone.get() || !queueManager.list(playerId).isEmpty()) {
                  Track next = queueManager.advance(playerId, null, false);
                  if (next != null) {
                    consumed.add(next);
                  }
                }
                Track tail;
                while ((tail = queueManager.advance(playerId, null, false)) != null) {
                  consumed.add(tail);
                }
                return consumed;
              });

      startLatch.countDown();
      producer.get(10, TimeUnit.SECONDS);
      List<Track> drained = consumer.get(10, TimeUnit.SECONDS);

      assertEquals(totalTracks, drained.size());
      Set<String> ids = new HashSet<>();
      for (Track track : drained) {
        assertTrue(ids.add(track.id()), "Duplicate track drained: " + track.id());
      }
      assertEquals(totalTracks, ids.size());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void testPushFrontIsBoundedWithoutBreakingPrevious() {
    when(config.getInt("limits.max-queue-size", 100)).thenReturn(5);
    for (int i = 1; i <= 5; i++) {
      queueManager.enqueue(playerId, new Track("q" + i, "Queue " + i, "Artist", 100L, "url" + i));
    }

    for (int i = 1; i <= 20; i++) {
      queueManager.pushFront(playerId, new Track("p" + i, "Prev " + i, "Artist", 100L, "purl" + i));
    }

    List<Track> listed = queueManager.list(playerId);
    assertTrue(listed.size() <= 15);
    assertEquals("p20", listed.get(0).id());
  }
}
