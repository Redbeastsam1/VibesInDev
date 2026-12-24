package dev.redbeastsam.vibesindev.audio;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class PlaybackClockTest {
  private static final int RATE = 192_000; // Stereo 48 kHz, 16-bit PCM.

  private static long ms(long millis) {
    return TimeUnit.MILLISECONDS.toNanos(millis);
  }

  @Test
  void minecraftPrimingFourBuffersDoesNotTriggerARewind() {
    PlaybackClock clock = new PlaybackClock(0, RATE);
    assertFalse(clock.shouldResync(10_000, ms(10_000))); // Waiting for the first decoded frame.
    for (int i = 0; i < 4; i++) clock.decoded(RATE, ms(100));
    assertEquals(0, clock.positionBytes(ms(100)));
    assertEquals(RATE / 2, clock.positionBytes(ms(600)));
    assertFalse(clock.shouldResync(148, ms(148)));
  }

  @Test
  void prefetchNeverTriggersPeriodicSeeksDuringLongPlayback() {
    PlaybackClock clock = new PlaybackClock(0, RATE);
    clock.decoded(4 * RATE, 0);
    for (int second = 1; second <= 3600; second++) {
      long t = ms(second * 1000L);
      clock.decoded(RATE, t);
      if (second % 5 == 0) {
        assertFalse(clock.shouldResync(second * 1000L + 148, t + ms(148)));
        assertEquals(second * (long) RATE, clock.positionBytes(t));
      }
    }
  }

  @Test
  void newDecoderStartsAtSeekOrPausedPositionWithoutCountingBufferedAudio() {
    PlaybackClock first = new PlaybackClock(0, RATE);
    first.decoded(4 * RATE, 0);
    long paused = first.positionBytes(ms(1250));
    PlaybackClock resumed = new PlaybackClock(paused, RATE);
    resumed.decoded(4 * RATE, ms(50_000));
    assertEquals(2 * RATE, resumed.positionBytes(ms(50_750)));
    PlaybackClock seek = new PlaybackClock(70 * RATE, RATE);
    seek.decoded(4 * RATE, ms(60_000));
    seek.decoded(4 * RATE, ms(63_000));
    assertFalse(seek.shouldResync(75_148, ms(65_000)));
    assertEquals(75 * RATE, seek.positionBytes(ms(65_000)));
  }

  @Test
  void clockStopsAtEndOfAvailableAudioAndExcludesStarvation() {
    PlaybackClock clock = new PlaybackClock(0, RATE);
    clock.decoded(RATE, ms(10));
    assertEquals(RATE, clock.positionBytes(ms(5010)));
    assertTrue(clock.shouldResync(5010, ms(5010)));
    clock.decoded(RATE, ms(5010));
    assertEquals(RATE, clock.positionBytes(ms(5010)));
    assertEquals(RATE + RATE / 2, clock.positionBytes(ms(5510)));
  }

  @Test
  void realDriftStillCorrectsInEitherDirectionAtDifferentSampleRates() {
    for (int rate : new int[] {88_200, 176_400, RATE}) {
      PlaybackClock clock = new PlaybackClock(rate * 10L, rate);
      clock.decoded(4 * rate, 0);
      assertFalse(clock.shouldResync(9_000, ms(1000)));
      assertFalse(clock.shouldResync(13_000, ms(1000)));
      assertTrue(clock.shouldResync(8_999, ms(1000)));
      assertTrue(clock.shouldResync(13_001, ms(1000)));
    }
  }
}
