package dev.redbeastsam.vibesindev.queue;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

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

  public MusicQueueManager(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  public void enqueue(UUID player, Track track) {
    if (player == null || track == null) return;

    int queueLimit = getMaxQueueSize();

    while (true) {
      Deque<Track> queue = queues.computeIfAbsent(player, ignored -> new ArrayDeque<>());
      synchronized (queue) {
        if (queues.get(player) != queue) {
          continue;
        }
        if (queue.size() >= queueLimit) {
          throw new IllegalStateException("Queue is full (maximum " + queueLimit + " tracks).");
        }

        insertTrack(queue, track, isShuffle(player));
        return;
      }
    }
  }

  public void pushFront(UUID player, Track track) {
    if (player == null || track == null) return;

    int maxPushSize = Math.max(getMaxQueueSize(), 0) + 10;

    while (true) {
      Deque<Track> queue = queues.computeIfAbsent(player, ignored -> new ArrayDeque<>());
      synchronized (queue) {
        if (queues.get(player) != queue) {
          continue;
        }
        queue.addFirst(track);
        while (queue.size() > maxPushSize) {
          queue.pollLast();
        }
        return;
      }
    }
  }

  public Track advance(UUID player, Track completedTrack, boolean naturalCompletion) {
    if (player == null) {
      return null;
    }
    RepeatMode repeat = getRepeatMode(player);

    if (naturalCompletion && repeat == RepeatMode.TRACK && completedTrack != null) {
      return completedTrack;
    }

    while (true) {
      Deque<Track> queue = queues.get(player);
      if (queue == null) {
        if (naturalCompletion && repeat == RepeatMode.QUEUE && completedTrack != null) {
          return completedTrack;
        }
        return null;
      }

      boolean shuffled = isShuffle(player);
      synchronized (queue) {
        if (queues.get(player) != queue) {
          continue;
        }
        Track track = queue.pollFirst();

        if (naturalCompletion && repeat == RepeatMode.QUEUE && completedTrack != null) {
          if (track == null) {
            track = completedTrack;
          } else {
            insertTrack(queue, completedTrack, shuffled);
          }
        }

        if (queue.isEmpty()) {
          queues.remove(player, queue);
        }
        return track;
      }
    }
  }

  public Track peekNext(UUID player, Track completedTrack, boolean naturalCompletion) {
    if (player == null) {
      return null;
    }
    RepeatMode repeat = getRepeatMode(player);

    if (naturalCompletion && repeat == RepeatMode.TRACK && completedTrack != null) {
      return completedTrack;
    }

    while (true) {
      Deque<Track> queue = queues.get(player);
      if (queue == null) {
        if (naturalCompletion && repeat == RepeatMode.QUEUE && completedTrack != null) {
          return completedTrack;
        }
        return null;
      }

      synchronized (queue) {
        if (queues.get(player) != queue) {
          continue;
        }
        if (queue.isEmpty()) {
          if (naturalCompletion && repeat == RepeatMode.QUEUE && completedTrack != null) {
            return completedTrack;
          }
          return null;
        }
        return queue.peekFirst();
      }
    }
  }

  private void insertTrack(Deque<Track> queue, Track track, boolean shuffled) {
    if (shuffled && !queue.isEmpty()) {
      // Keep index 0 undisturbed so peekNext()/preloading and UI order remain consistent.
      List<Track> list = new ArrayList<>(queue);
      int pos = 1 + java.util.concurrent.ThreadLocalRandom.current().nextInt(list.size());
      list.add(pos, track);
      queue.clear();
      queue.addAll(list);
    } else {
      queue.addLast(track);
    }
  }

  private int getMaxQueueSize() {
    var config = plugin.getConfig();
    return config != null ? config.getInt("limits.max-queue-size", 100) : 100;
  }

  private int getHistoryLimit() {
    var config = plugin.getConfig();
    return config != null ? config.getInt("playback.history-limit", 50) : 50;
  }

  public Track dequeue(UUID player) {
    return advance(player, null, false);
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
      Deque<Track> queue = queues.get(player);
      if (queue != null) {
        synchronized (queue) {
          if (queues.get(player) == queue && queue.size() > 1) {
            List<Track> list = new ArrayList<>(queue);
            java.util.Collections.shuffle(list);
            queue.clear();
            queue.addAll(list);
          }
        }
      }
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
    if (player == null || track == null) {
      return;
    }

    int historyLimit = getHistoryLimit();
    while (true) {
      Deque<Track> playerHistory = history.computeIfAbsent(player, ignored -> new ArrayDeque<>());
      synchronized (playerHistory) {
        if (history.get(player) != playerHistory) {
          continue;
        }
        playerHistory.addLast(track);

        // Keep in-memory history bounded.
        while (playerHistory.size() > historyLimit) {
          playerHistory.pollFirst();
        }
        break;
      }
    }

    // Persist to the SQLite database asynchronously.
    var server = plugin.getServer();
    if (server != null) {
      final UUID playerCopy = player;
      final Track trackCopy = track;
      server
          .getScheduler()
          .runTaskAsynchronously(
              plugin,
              () -> {
                var cache = plugin.cache();
                if (cache != null) {
                  cache.persistHistory(playerCopy, trackCopy);
                }
              });
    }
  }

  public Track previous(UUID player) {
    if (player == null) {
      return null;
    }
    ensureHistoryLoaded(player);

    while (true) {
      Deque<Track> playerHistory = history.get(player);
      if (playerHistory == null) {
        return null;
      }

      synchronized (playerHistory) {
        if (history.get(player) != playerHistory) {
          continue;
        }
        Track track = playerHistory.pollLast();

        if (playerHistory.isEmpty()) {
          history.remove(player, playerHistory);
        }

        return track;
      }
    }
  }

  public List<Track> list(UUID player) {
    if (player == null) {
      return List.of();
    }
    Deque<Track> queue = queues.get(player);

    if (queue == null) {
      return List.of();
    }

    synchronized (queue) {
      return List.copyOf(queue);
    }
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
    Deque<Track> playerHistory = history.get(player);
    if (playerHistory == null) {
      return List.of();
    }
    synchronized (playerHistory) {
      return List.copyOf(playerHistory);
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

    List<Track> persisted = cache.loadHistory(player);
    if (persisted == null || persisted.isEmpty()) {
      return;
    }

    // persisted is newest-first; we want oldest-first in the deque (tail = most recent)
    // so reverse it before adding
    List<Track> reversed = new ArrayList<>(persisted);
    java.util.Collections.reverse(reversed);
    int historyLimit = getHistoryLimit();

    while (true) {
      Deque<Track> deque = history.computeIfAbsent(player, ignored -> new ArrayDeque<>());
      synchronized (deque) {
        if (history.get(player) != deque) {
          continue;
        }
        if (deque.isEmpty()) { // Only seed if we have no in-session data yet
          deque.addAll(reversed);
          while (deque.size() > historyLimit) {
            deque.pollFirst();
          }
        }
        return;
      }
    }
  }

  public boolean remove(UUID player, int index) {
    if (player == null) {
      return false;
    }
    while (true) {
      Deque<Track> queue = queues.get(player);
      if (queue == null) {
        return false;
      }

      synchronized (queue) {
        if (queues.get(player) != queue) {
          continue;
        }
        if (index < 0 || index >= queue.size()) {
          return false;
        }

        List<Track> list = new ArrayList<>(queue);
        list.remove(index);
        queue.clear();
        queue.addAll(list);
        if (queue.isEmpty()) {
          queues.remove(player, queue);
        }
        return true;
      }
    }
  }

  public boolean move(UUID player, int from, int to) {
    if (player == null) {
      return false;
    }
    while (true) {
      Deque<Track> queue = queues.get(player);
      if (queue == null) {
        return false;
      }

      synchronized (queue) {
        if (queues.get(player) != queue) {
          continue;
        }
        if (from < 0 || from >= queue.size() || to < 0 || to >= queue.size()) {
          return false;
        }

        List<Track> list = new ArrayList<>(queue);
        Track track = list.remove(from);
        list.add(to, track);
        queue.clear();
        queue.addAll(list);
        return true;
      }
    }
  }

  public void clearQueue(UUID player) {
    if (player == null) {
      return;
    }
    Deque<Track> removed = queues.remove(player);
    if (removed != null) {
      synchronized (removed) {
        removed.clear();
      }
    }
  }

  public void clearHistory(UUID player) {
    if (player == null) {
      return;
    }
    Deque<Track> removed = history.remove(player);
    if (removed != null) {
      synchronized (removed) {
        removed.clear();
      }
    }
    historyLoaded.remove(player);
    var server = plugin.getServer();
    if (server != null) {
      server
          .getScheduler()
          .runTaskAsynchronously(
              plugin,
              () -> {
                var cache = plugin.cache();
                if (cache != null) {
                  cache.clearPlayerHistory(player);
                }
              });
    }
  }

  public void clear(UUID player) {
    if (player == null) {
      return;
    }
    Deque<Track> removedQueue = queues.remove(player);
    if (removedQueue != null) {
      synchronized (removedQueue) {
        removedQueue.clear();
      }
    }
    Deque<Track> removedHistory = history.remove(player);
    if (removedHistory != null) {
      synchronized (removedHistory) {
        removedHistory.clear();
      }
    }
    historyLoaded.remove(player);
    current.remove(player);
    shuffles.remove(player);
    repeatModes.remove(player);
  }

  public void shutdown() {
    queues.clear();
    history.clear();
    current.clear();
    shuffles.clear();
    repeatModes.clear();
    historyLoaded.clear();
  }
}
