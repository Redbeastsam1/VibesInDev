package dev.redbeastsam.vibesindev.party;

import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

public final class MusicParty {
  public enum RepeatMode {
    OFF,
    ONE,
    ALL
  }

  private final UUID partyId;
  private UUID owner;
  private final List<UUID> members = new ArrayList<>();
  private final Deque<Track> queue = new ArrayDeque<>();
  private final Deque<Track> history = new ArrayDeque<>();
  private Track currentTrack;
  private boolean paused;
  private boolean autoPaused;
  private boolean shuffle;
  private RepeatMode repeatMode = RepeatMode.OFF;
  private volatile boolean autoplay = true;
  private final int maxQueueSize;

  public MusicParty(UUID owner, int maxQueueSize) {
    this.partyId = UUID.randomUUID();
    this.owner = owner;
    this.maxQueueSize = maxQueueSize;
    members.add(owner);
  }

  // ============================================================
  // PARTY ID
  // ============================================================

  public UUID getPartyId() {
    return partyId;
  }

  // ============================================================
  // OWNER
  // ============================================================

  public UUID getOwner() {
    return owner;
  }

  public void setOwner(UUID owner) {
    this.owner = owner;
  }

  public boolean isOwner(UUID player) {
    return owner.equals(player);
  }

  // ============================================================
  // MEMBERS
  // ============================================================

  public synchronized boolean addMember(UUID player) {
    if (members.contains(player)) {
      return false;
    }

    members.add(player);

    return true;
  }

  public synchronized boolean removeMember(UUID player) {
    return members.remove(player);
  }

  public synchronized boolean hasMember(UUID player) {
    return members.contains(player);
  }

  public synchronized List<UUID> getMembers() {
    return Collections.unmodifiableList(new ArrayList<>(members));
  }

  public synchronized int getMemberCount() {
    return members.size();
  }

  public synchronized boolean isEmpty() {
    return members.isEmpty();
  }

  // ============================================================
  // QUEUE
  // ============================================================

  public synchronized void enqueue(Track track) {
    if (track == null) {
      return;
    }

    if (queue.size() >= maxQueueSize) {
      throw new IllegalStateException("Party queue is full (maximum " + maxQueueSize + " tracks).");
    }

    insertTrack(track);
  }

  public synchronized Track dequeue() {
    return queue.pollFirst();
  }

  /**
   * Advances the party queue, handling repeat modes and shuffle uniformly for both natural track
   * completion and manual skips.
   */
  public synchronized Track advance(boolean naturalCompletion) {
    if (naturalCompletion && repeatMode == RepeatMode.ONE && currentTrack != null) {
      return currentTrack;
    }

    Track next = queue.pollFirst();

    if (repeatMode == RepeatMode.ALL && currentTrack != null) {
      if (next != null) {
        insertTrack(currentTrack);
      } else if (naturalCompletion) {
        next = currentTrack;
      }
    }

    if (next != null && shuffle && queue.size() > 1) {
      promoteRandomHead();
    }

    return next;
  }

  private void insertTrack(Track track) {
    if (shuffle && !queue.isEmpty()) {
      // Keep index 0 undisturbed so peekNext()/preloading and queue display stay accurate.
      List<Track> list = new ArrayList<>(queue);
      int pos = 1 + java.util.concurrent.ThreadLocalRandom.current().nextInt(list.size());
      list.add(pos, track);
      queue.clear();
      queue.addAll(list);
    } else {
      queue.addLast(track);
    }
  }

  private void promoteRandomHead() {
    if (queue.size() <= 1) {
      return;
    }
    List<Track> list = new ArrayList<>(queue);
    int pickedIndex = java.util.concurrent.ThreadLocalRandom.current().nextInt(list.size());
    if (pickedIndex != 0) {
      Track chosen = list.remove(pickedIndex);
      list.add(0, chosen);
      queue.clear();
      queue.addAll(list);
    }
  }

  public synchronized Track peekNext() {
    if (repeatMode == RepeatMode.ONE) {
      return currentTrack;
    }
    Track next = queue.peekFirst();
    if (next == null && repeatMode == RepeatMode.ALL) {
      return currentTrack;
    }
    return next;
  }

  public synchronized Track peekQueue() {
    return queue.peekFirst();
  }

  public synchronized List<Track> getQueue() {
    return Collections.unmodifiableList(new ArrayList<>(queue));
  }

  public synchronized int getQueueSize() {
    return queue.size();
  }

  public synchronized void clearQueue() {
    queue.clear();
  }

  public synchronized void pushFront(Track track) {
    if (track != null) {
      queue.addFirst(track);
    }
  }

  public synchronized void addHistory(Track track) {
    if (track == null) {
      return;
    }
    history.addLast(track);
    while (history.size() > 50) {
      history.pollFirst();
    }
  }

  public synchronized Track previous() {
    return history.pollLast();
  }

  public synchronized List<Track> getHistory() {
    return Collections.unmodifiableList(new ArrayList<>(history));
  }

  public synchronized void clearHistory() {
    history.clear();
  }

  // ============================================================
  // CURRENT TRACK
  // ============================================================

  public Track getCurrentTrack() {
    return currentTrack;
  }

  public void setCurrentTrack(Track track) {
    currentTrack = track;
  }

  public void clearCurrentTrack() {
    currentTrack = null;
  }

  // ============================================================
  // PAUSED
  // ============================================================

  public boolean isPaused() {
    return paused;
  }

  public void setPaused(boolean paused) {
    this.paused = paused;
  }

  public boolean isAutoPaused() {
    return autoPaused;
  }

  public void setAutoPaused(boolean autoPaused) {
    this.autoPaused = autoPaused;
  }

  // ============================================================
  // SHUFFLE
  // ============================================================

  public synchronized boolean isShuffle() {
    return shuffle;
  }

  public synchronized void setShuffle(boolean shuffle) {
    boolean wasEnabled = this.shuffle;
    this.shuffle = shuffle;

    if (shuffle && !wasEnabled && queue.size() > 1) {
      List<Track> list = new ArrayList<>(queue);
      Collections.shuffle(list);
      queue.clear();
      queue.addAll(list);
    }
  }

  // ============================================================
  // REPEAT
  // ============================================================

  public synchronized RepeatMode getRepeatMode() {
    return repeatMode;
  }

  public synchronized void setRepeatMode(RepeatMode repeatMode) {
    this.repeatMode = (repeatMode == null) ? RepeatMode.OFF : repeatMode;
  }

  // ============================================================
  // REMOVE / MOVE QUEUE TRACK
  // ============================================================

  public synchronized boolean removeFromQueue(int index) {
    if (index < 0 || index >= queue.size()) {
      return false;
    }

    int currentIndex = 0;

    for (var iterator = queue.iterator(); iterator.hasNext(); ) {
      iterator.next();

      if (currentIndex == index) {
        iterator.remove();

        return true;
      }

      currentIndex++;
    }

    return false;
  }

  public synchronized boolean moveInQueue(int from, int to) {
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

  // ============================================================
  // STRING
  // ============================================================

  // ============================================================
  // AUTOPLAY
  // ============================================================

  public boolean isAutoplay() {
    return autoplay;
  }

  public void setAutoplay(boolean autoplay) {
    this.autoplay = autoplay;
  }

  @Override
  public String toString() {
    return "MusicParty{"
        + "partyId="
        + partyId
        + ", owner="
        + owner
        + ", members="
        + members.size()
        + ", queue="
        + queue.size()
        + ", currentTrack="
        + currentTrack
        + ", paused="
        + paused
        + ", shuffle="
        + shuffle
        + ", repeatMode="
        + repeatMode
        + '}';
  }
}
