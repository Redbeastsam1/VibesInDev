package dev.redbeastsam.vibesindev.model;

public record Track(
    String id, String title, String artist, long durationSeconds, String sourceUrl) {
  public long durationMs() {
    return durationSeconds * 1000L;
  }

  public String durationText() {
    return durationSeconds <= 0 ? "Unknown" : formatDuration(durationSeconds);
  }

  public static String formatDuration(long seconds) {
    return formatDuration(seconds, true);
  }

  public static String formatDuration(long seconds, boolean padLeading) {
    long totalSeconds = Math.max(0L, seconds);
    long h = totalSeconds / 3600L;
    long m = (totalSeconds % 3600L) / 60L;
    long s = totalSeconds % 60L;
    if (h > 0) {
      return (padLeading ? "%02d:%02d:%02d" : "%d:%02d:%02d").formatted(h, m, s);
    }
    return (padLeading ? "%02d:%02d" : "%d:%02d").formatted(m, s);
  }
}
