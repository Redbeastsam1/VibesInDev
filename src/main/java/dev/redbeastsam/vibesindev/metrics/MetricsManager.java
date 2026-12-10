package dev.redbeastsam.vibesindev.metrics;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import java.util.EnumMap;
import java.util.concurrent.atomic.AtomicLong;

public final class MetricsManager {
  private enum Metric {
    TRACKS_REQUESTED,
    TRACKS_PLAYED,
    TRACKS_COMPLETED,
    TRACKS_FAILED,
    CACHE_HITS,
    CACHE_MISSES,
    YT_DLP_FAILURES,
    FFMPEG_FAILURES,
    DISCONNECTS
  }

  private final EnumMap<Metric, AtomicLong> counters = new EnumMap<>(Metric.class);

  public MetricsManager(VibesInDevPlugin plugin) {
    for (Metric m : Metric.values()) {
      counters.put(m, new AtomicLong());
    }
  }

  public void incrementTracksRequested() { counters.get(Metric.TRACKS_REQUESTED).incrementAndGet(); }
  public void incrementTracksPlayed() { counters.get(Metric.TRACKS_PLAYED).incrementAndGet(); }
  public void incrementTracksCompleted() { counters.get(Metric.TRACKS_COMPLETED).incrementAndGet(); }
  public void incrementTracksFailed() { counters.get(Metric.TRACKS_FAILED).incrementAndGet(); }
  public void incrementCacheHits() { counters.get(Metric.CACHE_HITS).incrementAndGet(); }
  public void incrementCacheMisses() { counters.get(Metric.CACHE_MISSES).incrementAndGet(); }
  public void incrementYtDlpFailures() { counters.get(Metric.YT_DLP_FAILURES).incrementAndGet(); }
  public void incrementFfmpegFailures() { counters.get(Metric.FFMPEG_FAILURES).incrementAndGet(); }
  public void incrementDisconnects() { counters.get(Metric.DISCONNECTS).incrementAndGet(); }

  public long getTracksRequested() { return counters.get(Metric.TRACKS_REQUESTED).get(); }
  public long getTracksPlayed() { return counters.get(Metric.TRACKS_PLAYED).get(); }
  public long getTracksCompleted() { return counters.get(Metric.TRACKS_COMPLETED).get(); }
  public long getTracksFailed() { return counters.get(Metric.TRACKS_FAILED).get(); }
  public long getCacheHits() { return counters.get(Metric.CACHE_HITS).get(); }
  public long getCacheMisses() { return counters.get(Metric.CACHE_MISSES).get(); }
  public long getYtDlpFailures() { return counters.get(Metric.YT_DLP_FAILURES).get(); }
  public long getFfmpegFailures() { return counters.get(Metric.FFMPEG_FAILURES).get(); }
  public long getDisconnects() { return counters.get(Metric.DISCONNECTS).get(); }
}
