package dev.redbeastsam.vibesindev.queue;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.recommendation.RecommendationManager.Outcome;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

public final class MusicQueueManager {
  private final VibesInDevPlugin plugin;
  private final ConcurrentMap<UUID, Deque<Track>> queues = new ConcurrentHashMap<>();
  private final ConcurrentMap<UUID, Deque<Track>> history = new ConcurrentHashMap<>();
  private final ConcurrentMap<UUID, Track> current = new ConcurrentHashMap<>();
  private final ConcurrentMap<UUID, RepeatMode> repeatModes = new ConcurrentHashMap<>();
  private final ConcurrentMap<UUID, Boolean> shuffles = new ConcurrentHashMap<>();

  /** Tracks which players already had their history loaded from the DB this session. */
  private final java.util.Set<UUID> historyLoaded =
      java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());

  private final ConcurrentHashMap<UUID, CompletableFuture<Void>> historyDbChains =
      new ConcurrentHashMap<>();
  private final ExecutorService historyDbExecutor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "VibesInDev-HistoryDB");
            t.setDaemon(true);
            return t;
          });
  private volatile boolean shuttingDown = false;

  public MusicQueueManager(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  public void enqueue(UUID player, Track track) {
    if (player == null || track == null) return;
    int queueLimit = getMaxQueueSize();
    boolean shuffled = isShuffle(player);
    withDeque(
        queues,
        player,
        true,
        queue -> {
          if (queue.size() >= queueLimit) {
            throw new IllegalStateException("Queue is full (maximum " + queueLimit + " tracks).");
          }
          TrackDeck.insertTrack(queue, track, shuffled);
          return null;
        },
        () -> null);
  }

  public void pushFront(UUID player, Track track) {
    if (player == null || track == null) return;
    int maxQueueSize = getMaxQueueSize();
    withDeque(
        queues,
        player,
        true,
        queue -> {
          TrackDeck.pushFront(queue, track, maxQueueSize);
          return null;
        },
        () -> null);
  }

  public Track advance(UUID player, Track completedTrack, boolean naturalCompletion) {
    if (player == null) {
      return null;
    }
    RepeatMode repeat = getRepeatMode(player);
    if (naturalCompletion && repeat == RepeatMode.TRACK && completedTrack != null) {
      return completedTrack;
    }
    boolean repeatAll = repeat == RepeatMode.QUEUE;
    boolean shuffled = isShuffle(player);
    return withDeque(
        queues,
        player,
        false,
        queue -> {
          Track track =
              TrackDeck.advance(
                  queue, completedTrack, naturalCompletion, false, repeatAll, shuffled, false);
          if (queue.isEmpty()) {
            queues.remove(player, queue);
          }
          return track;
        },
        () -> (naturalCompletion && repeatAll && completedTrack != null) ? completedTrack : null);
  }

  public Track peekNext(UUID player, Track completedTrack, boolean naturalCompletion) {
    if (player == null) {
      return null;
    }
    RepeatMode repeat = getRepeatMode(player);
    if (naturalCompletion && repeat == RepeatMode.TRACK && completedTrack != null) {
      return completedTrack;
    }
    Supplier<Track> repeatFallback =
        () ->
            (naturalCompletion && repeat == RepeatMode.QUEUE && completedTrack != null)
                ? completedTrack
                : null;
    return withDeque(
        queues,
        player,
        false,
        queue -> queue.isEmpty() ? repeatFallback.get() : queue.peekFirst(),
        repeatFallback);
  }

  private <R> R withDeque(
      ConcurrentMap<UUID, Deque<Track>> map,
      UUID key,
      boolean create,
      Function<Deque<Track>, R> action,
      Supplier<R> onMissing) {
    while (true) {
      Deque<Track> deque =
          create ? map.computeIfAbsent(key, ignored -> new ArrayDeque<>()) : map.get(key);
      if (deque == null) {
        return onMissing.get();
      }
      synchronized (deque) {
        if (map.get(key) != deque) {
          continue;
        }
        return action.apply(deque);
      }
    }
  }

  private static void clearDeque(ConcurrentMap<UUID, Deque<Track>> map, UUID player) {
    Deque<Track> removed = map.remove(player);
    if (removed != null) {
      synchronized (removed) {
        removed.clear();
      }
    }
  }

  private int getMaxQueueSize() {
    var config = plugin.getConfig();
    return config != null ? config.getInt("limits.max-queue-size", 100) : 100;
  }

  private int getHistoryLimit() {
    var config = plugin.getConfig();
    return config != null ? Math.max(0, config.getInt("playback.history-limit", 50)) : 50;
  }

  public RepeatMode getRepeatMode(UUID player) {
    if (player == null) {
      return RepeatMode.OFF;
    }
    return repeatModes.getOrDefault(player, RepeatMode.OFF);
  }

  public void setRepeatMode(UUID player, RepeatMode mode) {
    if (player == null) {
      return;
    }
    repeatModes.put(player, mode == null ? RepeatMode.OFF : mode);
  }

  public boolean isShuffle(UUID player) {
    if (player == null) {
      return false;
    }
    return shuffles.getOrDefault(player, false);
  }

  public void setShuffle(UUID player, boolean enabled) {
    if (player == null) {
      return;
    }
    boolean wasEnabled = isShuffle(player);
    shuffles.put(player, enabled);

    if (enabled && !wasEnabled) {
      withDeque(
          queues,
          player,
          false,
          queue -> {
            TrackDeck.shuffle(queue);
            return null;
          },
          () -> null);
    }
  }

  public void setCurrent(UUID player, Track track) {
    if (player == null) {
      return;
    }
    if (track == null) {
      current.remove(player);
    } else {
      current.put(player, track);
    }
  }

  public Track current(UUID player) {
    if (player == null) {
      return null;
    }
    return current.get(player);
  }

  public void addHistory(UUID player, Track track) {
    addHistory(player, track, Outcome.MANUAL_STOP);
  }

  public void addHistory(UUID player, Track track, Outcome outcome) {
    if (player == null || track == null) {
      return;
    }

    int historyLimit = getHistoryLimit();
    withDeque(
        history,
        player,
        true,
        playerHistory -> {
          TrackDeck.addHistory(playerHistory, track, historyLimit);
          return null;
        },
        () -> null);

    // Persist to the SQLite database asynchronously, serialized per player.
    final UUID playerCopy = player;
    final Track trackCopy = track;
    enqueueHistoryDbTask(
        playerCopy,
        () -> {
          var cache = plugin.cache();
          if (cache != null) {
            cache.persistHistory(playerCopy, trackCopy, outcome);
          }
        });
  }

  public Track previous(UUID player) {
    if (player == null) {
      return null;
    }
    ensureHistoryLoaded(player);
    return withDeque(
        history,
        player,
        false,
        playerHistory -> {
          Track track = playerHistory.pollLast();
          if (playerHistory.isEmpty()) {
            history.remove(player, playerHistory);
          }
          return track;
        },
        () -> null);
  }

  public int size(UUID player) {
    return withDeque(queues, player, false, Deque::size, () -> 0);
  }

  public List<Track> list(UUID player) {
    return snapshotDeque(queues, player);
  }

  /**
   * Returns the player's history. On the first call per session, loads persisted history from
   * SQLite so it survives server restarts.
   */
  public List<Track> history(UUID player) {
    if (player == null) {
      return List.of();
    }
    ensureHistoryLoaded(player);
    return snapshotDeque(history, player);
  }

  private static List<Track> snapshotDeque(ConcurrentMap<UUID, Deque<Track>> map, UUID player) {
    if (player == null) {
      return List.of();
    }
    Deque<Track> deque = map.get(player);
    if (deque == null) {
      return List.of();
    }
    synchronized (deque) {
      return List.copyOf(deque);
    }
  }

  /**
   * Loads history from the database into the in-memory deque, but only once per player per server
   * session.
   */
  private void ensureHistoryLoaded(UUID player) {
    if (player == null || historyLoaded.contains(player)) {
      return;
    }
    var cache = plugin.cache();
    if (cache == null) {
      return;
    }
    if (!historyLoaded.add(player)) {
      return;
    }

    CompletableFuture<Void> pending = historyDbChains.get(player);
    if (pending != null && !pending.isDone()) {
      try {
        pending.get(2, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (Exception ignored) {
      }
    }

    List<Track> persisted = cache.loadHistory(player);
    if (persisted == null || persisted.isEmpty()) {
      return;
    }

    // persisted is newest-first; we want oldest-first in the deque (tail = most recent)
    // so reverse it before adding
    List<Track> reversed = new ArrayList<>(persisted);
    java.util.Collections.reverse(reversed);
    int historyLimit = getHistoryLimit();

    withDeque(
        history,
        player,
        true,
        deque -> {
          if (deque.isEmpty()) { // Only seed if we have no in-session data yet
            deque.addAll(reversed);
            while (deque.size() > historyLimit) {
              deque.pollFirst();
            }
          }
          return null;
        },
        () -> null);
  }

  public boolean remove(UUID player, int index) {
    if (player == null) {
      return false;
    }
    return withDeque(
        queues,
        player,
        false,
        queue -> {
          boolean removed = TrackDeck.removeAt(queue, index);
          if (removed && queue.isEmpty()) {
            queues.remove(player, queue);
          }
          return removed;
        },
        () -> false);
  }

  public boolean move(UUID player, int from, int to) {
    if (player == null) {
      return false;
    }
    return withDeque(queues, player, false, queue -> TrackDeck.move(queue, from, to), () -> false);
  }

  public void clearQueue(UUID player) {
    if (player != null) {
      clearDeque(queues, player);
    }
  }

  public void clearHistory(UUID player) {
    if (player == null) {
      return;
    }
    clearDeque(history, player);
    historyLoaded.remove(player);
    final UUID playerCopy = player;
    enqueueHistoryDbTask(
        playerCopy,
        () -> {
          var cache = plugin.cache();
          if (cache != null) {
            cache.clearPlayerHistory(playerCopy);
          }
        });
  }

  public void clear(UUID player) {
    if (player == null) {
      return;
    }
    clearDeque(queues, player);
    clearDeque(history, player);
    historyLoaded.remove(player);
    current.remove(player);
    shuffles.remove(player);
    repeatModes.remove(player);
  }

  public void shutdown() {
    shuttingDown = true;
    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (!historyDbChains.isEmpty()) {
      List<CompletableFuture<Void>> active = new ArrayList<>();
      for (CompletableFuture<Void> f : historyDbChains.values()) {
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
    historyDbExecutor.shutdown();
    try {
      long remainingNanos =
          Math.max(TimeUnit.MILLISECONDS.toNanos(100), deadlineNanos - System.nanoTime());
      if (!historyDbExecutor.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS)) {
        historyDbExecutor.shutdownNow();
      }
    } catch (InterruptedException e) {
      historyDbExecutor.shutdownNow();
      Thread.currentThread().interrupt();
    }
    historyDbChains.clear();
    queues.clear();
    history.clear();
    current.clear();
    shuffles.clear();
    repeatModes.clear();
    historyLoaded.clear();
  }

  private void enqueueHistoryDbTask(UUID player, Runnable task) {
    if (player == null || shuttingDown) {
      return;
    }
    CompletableFuture<Void> created =
        historyDbChains.compute(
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
                                .warning("History DB task failed: " + t.getMessage());
                          }
                        }
                      },
                      historyDbExecutor);
            });
    created.whenComplete((ignored, ex) -> historyDbChains.remove(player, created));
  }
}
