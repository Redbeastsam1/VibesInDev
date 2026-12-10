package dev.redbeastsam.vibesindev.queue;

import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** Shared deque operations for track queues and playback histories. */
public final class TrackDeck {
  private TrackDeck() {}

  public static void insertTrack(Deque<Track> queue, Track track, boolean shuffled) {
    if (shuffled && !queue.isEmpty()) {
      // Keep index 0 undisturbed so peekNext()/preloading and UI order remain consistent.
      List<Track> list = new ArrayList<>(queue);
      int pos = 1 + ThreadLocalRandom.current().nextInt(list.size());
      list.add(pos, track);
      queue.clear();
      queue.addAll(list);
    } else {
      queue.addLast(track);
    }
  }

  public static void pushFront(Deque<Track> queue, Track track, int maxQueueSize) {
    int maxPushSize = Math.max(maxQueueSize, 0) + 10;
    queue.addFirst(track);
    while (queue.size() > maxPushSize) {
      queue.pollLast();
    }
  }

  public static void addHistory(Deque<Track> history, Track track, int limit) {
    history.addLast(track);
    while (history.size() > limit) {
      history.pollFirst();
    }
  }

  public static void shuffle(Deque<Track> queue) {
    if (queue.size() > 1) {
      List<Track> list = new ArrayList<>(queue);
      Collections.shuffle(list);
      queue.clear();
      queue.addAll(list);
    }
  }

  public static boolean removeAt(Deque<Track> queue, int index) {
    if (index < 0 || index >= queue.size()) {
      return false;
    }
    List<Track> list = new ArrayList<>(queue);
    list.remove(index);
    queue.clear();
    queue.addAll(list);
    return true;
  }

  public static boolean move(Deque<Track> queue, int from, int to) {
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

  public static Track advance(
      Deque<Track> queue,
      Track currentTrack,
      boolean naturalCompletion,
      boolean repeatOne,
      boolean repeatAll,
      boolean shuffled,
      boolean requeueOnManual) {
    if (naturalCompletion && repeatOne && currentTrack != null) {
      return currentTrack;
    }
    Track next = queue.pollFirst();
    if (repeatAll && currentTrack != null && (naturalCompletion || requeueOnManual)) {
      if (next != null) {
        insertTrack(queue, currentTrack, shuffled);
      } else if (naturalCompletion) {
        next = currentTrack;
      }
    }
    return next;
  }
}
