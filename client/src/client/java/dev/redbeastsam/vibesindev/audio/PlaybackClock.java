package dev.redbeastsam.vibesindev.audio;

/**
 * Estimates playback from the first PCM handoff. Minecraft queues several seconds of PCM
 * before the listener hears it. Reading another buffer extends the playable range only.
 * Each decoder owns a new clock, including after a seek, resume or recovery.
 */
final class PlaybackClock {
  private static final long DRIFT_LIMIT_MS = 2_000L;
  private final long startBytes;
  private final long bytesPerSecond;
  private long decodedBytes;
  private long originNanos;

  PlaybackClock(long startBytes, long bytesPerSecond) {
    this.startBytes = startBytes;
    this.bytesPerSecond = bytesPerSecond;
  }

  // Called on the sound thread. The game thread reads the clock during sync and pause.
  synchronized void decoded(int count, long nowNanos) {
    if (count <= 0) return;
    if (decodedBytes == 0) {
      originNanos = nowNanos;
    } else {
      // If the queue drained, exclude the time spent waiting for more PCM.
      long availableNanos = (long) (decodedBytes * 1_000_000_000.0 / bytesPerSecond);
      if (nowNanos - originNanos > availableNanos) originNanos = nowNanos - availableNanos;
    }
    decodedBytes += count;
  }

  synchronized long positionBytes(long nowNanos) {
    if (decodedBytes == 0) return startBytes;
    long elapsed = Math.max(0L, nowNanos - originNanos);
    long consumed = (long) (elapsed * (double) bytesPerSecond / 1_000_000_000.0);
    return startBytes + Math.min(decodedBytes, consumed);
  }

  synchronized boolean shouldResync(long serverMs, long nowNanos) {
    if (decodedBytes == 0 || serverMs < 0) return false;
    long localMs = positionBytes(nowNanos) * 1000L / bytesPerSecond;
    return Math.abs(localMs - serverMs) > DRIFT_LIMIT_MS;
  }
}
