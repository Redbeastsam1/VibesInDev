package dev.redbeastsam.vibesindev.party;

import static org.junit.jupiter.api.Assertions.*;

import dev.redbeastsam.vibesindev.model.Track;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MusicPartyTest {
  private MusicParty party;
  private final UUID owner = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    party = new MusicParty(owner, 100);
  }

  @Test
  void testAddHistoryAndPrevious() {
    Track track1 = new Track("1", "Song 1", "Artist 1", 100L, "url1");
    Track track2 = new Track("2", "Song 2", "Artist 2", 120L, "url2");

    party.addHistory(track1);
    party.addHistory(track2);

    assertEquals(2, party.getHistory().size());
    assertEquals(track2, party.previous());
    assertEquals(track1, party.previous());
    assertNull(party.previous());
  }

  @Test
  void testHistoryCapacityCapAt50() {
    for (int i = 0; i < 60; i++) {
      party.addHistory(new Track("id" + i, "Title " + i, "Artist", 100L, "url"));
    }

    assertEquals(50, party.getHistory().size());
    // The oldest 10 were discarded; the newest is id59
    assertEquals("id59", party.previous().id());
  }

  @Test
  void testPushFront() {
    Track t1 = new Track("1", "Song 1", "Artist", 100L, "url");
    Track t2 = new Track("2", "Song 2", "Artist", 100L, "url");

    party.enqueue(t1);
    party.pushFront(t2);

    assertEquals(2, party.getQueueSize());
    assertEquals(t2, party.dequeue());
    assertEquals(t1, party.dequeue());
  }

  @Test
  void testClearHistory() {
    party.addHistory(new Track("1", "Song 1", "Artist", 100L, "url"));
    assertEquals(1, party.getHistory().size());

    party.clearHistory();
    assertEquals(0, party.getHistory().size());
    assertNull(party.previous());
  }

  @Test
  void testSetRepeatModeNullDefaultsToOff() {
    party.setRepeatMode(MusicParty.RepeatMode.ALL);
    assertEquals(MusicParty.RepeatMode.ALL, party.getRepeatMode());

    party.setRepeatMode(null);
    assertEquals(MusicParty.RepeatMode.OFF, party.getRepeatMode());
  }

  @Test
  void testAdvanceRepeatAllRequeuesCurrentTrackOnNaturalAndManualAdvance() {
    Track t1 = new Track("1", "Song 1", "Artist", 100L, "url1");
    Track t2 = new Track("2", "Song 2", "Artist", 100L, "url2");
    Track t3 = new Track("3", "Song 3", "Artist", 100L, "url3");

    party.setRepeatMode(MusicParty.RepeatMode.ALL);
    party.setCurrentTrack(t1);
    party.enqueue(t2);
    party.enqueue(t3);

    // Manual skip (naturalCompletion = false) advances to t2 and re-enqueues t1
    Track next = party.advance(false);
    assertEquals(t2, next);
    assertEquals(java.util.List.of(t3, t1), party.getQueue());

    // Natural completion advances to t3 and re-enqueues t2
    party.setCurrentTrack(t2);
    Track nextNatural = party.advance(true);
    assertEquals(t3, nextNatural);
    assertEquals(java.util.List.of(t1, t2), party.getQueue());
  }

  @Test
  void testAdvanceRepeatOneRepeatsOnlyOnNaturalCompletion() {
    Track t1 = new Track("1", "Song 1", "Artist", 100L, "url1");
    Track t2 = new Track("2", "Song 2", "Artist", 100L, "url2");

    party.setRepeatMode(MusicParty.RepeatMode.ONE);
    party.setCurrentTrack(t1);
    party.enqueue(t2);

    assertEquals(t1, party.advance(true));
    assertEquals(t2, party.advance(false));
  }

  @Test
  void testEnqueueWithShuffleKeepsHeadStable() {
    Track t1 = new Track("1", "Song 1", "Artist", 100L, "url1");
    party.enqueue(t1);
    party.setShuffle(true);

    for (int i = 2; i <= 10; i++) {
      party.enqueue(new Track("" + i, "Song " + i, "Artist", 100L, "url" + i));
    }

    assertEquals(t1, party.peekQueue());
    assertEquals(10, party.getQueueSize());
  }

  @Test
  void testPeekNextMatchesAdvanceWhenShuffleEnabled() {
    for (int i = 1; i <= 15; i++) {
      party.enqueue(new Track("" + i, "Song " + i, "Artist", 100L, "url" + i));
    }
    party.setShuffle(true);
    for (int i = 16; i <= 20; i++) {
      party.enqueue(new Track("" + i, "Song " + i, "Artist", 100L, "url" + i));
    }

    party.setCurrentTrack(party.advance(false));
    assertNotNull(party.getCurrentTrack());

    int steps = 0;
    while (party.getQueueSize() > 0) {
      Track expected = party.peekNext();
      Track actual = party.advance(true);
      assertEquals(expected, actual);
      party.setCurrentTrack(actual);
      steps++;
    }
    assertEquals(19, steps);

    // Also verify with RepeatMode.ALL + shuffle enabled
    for (int i = 1; i <= 5; i++) {
      party.enqueue(new Track("r" + i, "Repeat " + i, "Artist", 100L, "rurl" + i));
    }
    party.setRepeatMode(MusicParty.RepeatMode.ALL);
    party.setCurrentTrack(party.advance(false));
    for (int i = 0; i < 15; i++) {
      Track expected = party.peekNext();
      Track actual = party.advance(true);
      assertEquals(expected, actual);
      party.setCurrentTrack(actual);
    }
  }

  @Test
  void testIsOwnerIsNullSafe() {
    MusicParty nullOwnerParty = new MusicParty(null, 10);
    assertNull(nullOwnerParty.getOwner());
    assertFalse(nullOwnerParty.isOwner(owner));
    assertFalse(nullOwnerParty.isOwner(null));

    assertTrue(party.isOwner(owner));
    assertFalse(party.isOwner(null));

    UUID newOwner = UUID.randomUUID();
    party.setOwner(newOwner);
    assertEquals(newOwner, party.getOwner());
    assertTrue(party.isOwner(newOwner));
  }

  @Test
  void testPushFrontIsBoundedWithoutBreakingPrevious() {
    MusicParty smallParty = new MusicParty(owner, 5);
    for (int i = 1; i <= 5; i++) {
      smallParty.enqueue(new Track("q" + i, "Queue " + i, "Artist", 100L, "url" + i));
    }

    for (int i = 1; i <= 20; i++) {
      smallParty.pushFront(new Track("p" + i, "Prev " + i, "Artist", 100L, "purl" + i));
    }

    assertTrue(smallParty.getQueueSize() <= 15);
    assertEquals("p20", smallParty.peekQueue().id());
  }

  @Test
  void testSynchronizedStateAndToString() {
    Track track = new Track("1", "Song 1", "Artist", 100L, "url1");
    party.setCurrentTrack(track);
    assertEquals(track, party.getCurrentTrack());
    party.setPaused(true);
    assertTrue(party.isPaused());
    party.setAutoPaused(true);
    assertTrue(party.isAutoPaused());

    String summary = party.toString();
    assertTrue(summary.contains("MusicParty{"));
    assertTrue(summary.contains("paused=true"));

    party.clearCurrentTrack();
    assertNull(party.getCurrentTrack());
  }
}
