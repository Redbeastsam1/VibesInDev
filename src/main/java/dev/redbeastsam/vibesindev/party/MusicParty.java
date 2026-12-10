package dev.redbeastsam.vibesindev.party;

import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.queue.TrackDeck;
import java.util.ArrayDeque;
import java.util.ArrayList;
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
    if (owner != null) {
      members.add(owner);
    }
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

  public synchronized UUID getOwner() {
    return owner;
  }

  public synchronized void setOwner(UUID owner) {
    this.owner = owner;
  }

  public synchronized boolean isOwner(UUID player) {
    return owner != null && owner.equals(player);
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
    return List.copyOf(members);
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

    TrackDeck.insertTrack(queue, track, shuffle);
  }

  public synchronized Track dequeue() {
    return queue.pollFirst();
  }

  /**
   * Advances the party queue, handling repeat modes and shuffle uniformly for both natural track
   * completion and manual skips.
   */
  public synchronized Track advance(boolean naturalCompletion) {
    return TrackDeck.advance(
        queue,
        currentTrack,
        naturalCompletion,
        repeatMode == RepeatMode.ONE,
        repeatMode == RepeatMode.ALL,
        shuffle,
        true);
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
    return List.copyOf(queue);
  }

  public synchronized int getQueueSize() {
    return queue.size();
  }

  public synchronized void clearQueue() {
    queue.clear();
  }

  public synchronized void pushFront(Track track) {
    if (track != null) {
      TrackDeck.pushFront(queue, track, maxQueueSize);
    }
  }

  public synchronized void addHistory(Track track) {
    if (track != null) {
      TrackDeck.addHistory(history, track, 50);
    }
  }

  public synchronized Track previous() {
    return history.pollLast();
  }

  public synchronized List<Track> getHistory() {
    return List.copyOf(history);
  }

  public synchronized void clearHistory() {
    history.clear();
  }

  // ============================================================
  // CURRENT TRACK
  // ============================================================

  public synchronized Track getCurrentTrack() {
    return currentTrack;
  }

  public synchronized void setCurrentTrack(Track track) {
    currentTrack = track;
  }

  public synchronized void clearCurrentTrack() {
    currentTrack = null;
  }

  // ============================================================
  // PAUSED
  // ============================================================

  public synchronized boolean isPaused() {
    return paused;
  }

  public synchronized void setPaused(boolean paused) {
    this.paused = paused;
  }

  public synchronized boolean isAutoPaused() {
    return autoPaused;
  }

  public synchronized void setAutoPaused(boolean autoPaused) {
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

    if (shuffle && !wasEnabled) {
      TrackDeck.shuffle(queue);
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
    return TrackDeck.removeAt(queue, index);
  }

  public synchronized boolean moveInQueue(int from, int to) {
    return TrackDeck.move(queue, from, to);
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
  public synchronized String toString() {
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
