package dev.redbeastsam.vibesindev.playback;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.util.ProcessRunner;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates asynchronous track preparation (cache validation, lazy Spotify resolution, download,
 * FFmpeg conversion, metadata persistence, and deduplication/cancellation of in-flight jobs).
 */
public final class TrackPreparationCoordinator {
  private final VibesInDevPlugin plugin;
  private final ConcurrentHashMap<String, CompletableFuture<Path>> activePreparations =
      new ConcurrentHashMap<>();

  public TrackPreparationCoordinator(VibesInDevPlugin plugin) {
    this.plugin = Objects.requireNonNull(plugin, "plugin");
  }

  /**
   * Prepares playable audio for {@code track}, serving valid cached audio immediately or
   * deduplicating an in-flight download/conversion pipeline.
   */
  public CompletableFuture<Path> prepareTrack(Track track) {
    Objects.requireNonNull(track, "track");

    if (plugin.cache().hasAudio(track.id())) {
      Track cached = plugin.cache().readMetadataQuietly(track.id());
      if (isCacheMetadataStale(track, cached)) {
        plugin
            .getLogger()
            .warning(
                "[VibesInDev] Invalidating stale/corrupted cache for track: "
                    + track.id()
                    + " (cached: "
                    + cached.title()
                    + " - "
                    + cached.artist()
                    + ", requested: "
                    + track.title()
                    + " - "
                    + track.artist()
                    + ")");
        plugin.cache().invalidate(track.id());
      } else {
        plugin.getLogger().info("[VibesInDev] Cache HIT for track: " + track.id());
        plugin.metrics().incrementCacheHits();
        return CompletableFuture.completedFuture(plugin.cache().audio(track.id()));
      }
    }

    plugin.getLogger().info("[VibesInDev] Cache MISS for track: " + track.id());
    plugin.metrics().incrementCacheMisses();

    AtomicBoolean created = new AtomicBoolean(false);
    CompletableFuture<Path> future =
        activePreparations.computeIfAbsent(
            track.id(),
            id -> {
              created.set(true);
              return buildPreparationPipeline(track);
            });

    if (created.get()) {
      future.whenComplete((path, error) -> activePreparations.remove(track.id(), future));
    }

    return future;
  }

  /** Triggers preparation only if the track is neither cached nor already being prepared. */
  public void preloadIfNeeded(Track track) {
    if (track != null && !plugin.cache().hasAudio(track.id()) && !isPreparing(track.id())) {
      prepareTrack(track);
    }
  }

  public boolean isPreparing(String trackId) {
    return trackId != null && activePreparations.containsKey(trackId);
  }

  int activePreparationCount() {
    return activePreparations.size();
  }

  /**
   * Cancels an in-flight preparation for {@code trackId} if no active session still needs it.
   *
   * @param trackId track identifier to check
   * @param sessions current playback sessions across solo players and parties
   */
  public void cancelPreparationIfNotNeeded(String trackId, Collection<PlaybackSession> sessions) {
    if (trackId == null) {
      return;
    }

    boolean needed =
        sessions != null
            && sessions.stream()
                .anyMatch(
                    s ->
                        s != null
                            && s.getTrack() != null
                            && trackId.equals(s.getTrack().id())
                            && (s.getState() == PlaybackState.PREPARING
                                || s.getState() == PlaybackState.PLAYING));

    if (!needed) {
      CompletableFuture<Path> prep = activePreparations.get(trackId);
      if (prep != null && activePreparations.remove(trackId, prep)) {
        plugin.getLogger().info("[VibesInDev] Cancelling preparation for track: " + trackId);
        prep.cancel(true);
        ProcessRunner.cancelProcessesContaining(trackId);
      }
    }
  }

  /**
   * Detects stale or corrupted cache metadata (e.g., title mismatch or legacy title==artist regex
   * corruption).
   */
  static boolean isCacheMetadataStale(Track requested, Track cached) {
    if (requested == null || cached == null) {
      return false;
    }
    boolean titleMismatch =
        requested.title() != null
            && !requested.title().equalsIgnoreCase(requested.id())
            && !requested.title().equalsIgnoreCase(cached.title());
    boolean corruptOldRegex =
        cached.title() != null
            && cached.title().equalsIgnoreCase(cached.artist())
            && (requested.title() == null
                || !requested.title().equalsIgnoreCase(requested.artist()));
    return titleMismatch || corruptOldRegex;
  }

  private CompletableFuture<Path> buildPreparationPipeline(Track track) {
    CompletableFuture<Track> resolvedTrackFuture;

    if (track.sourceUrl() != null && track.sourceUrl().startsWith("spotify-lazy:")) {
      resolvedTrackFuture =
          plugin
              .ytDlp()
              .searchAndResolve(track.title(), track.artist(), track.durationSeconds())
              .thenApply(
                  realTrack ->
                      new Track(
                          track.id(), // Keep the Spotify ID so caching works correctly
                          track.title(),
                          track.artist(),
                          track.durationSeconds(),
                          realTrack.sourceUrl() // use YouTube URL for downloading
                          ));
    } else {
      resolvedTrackFuture = CompletableFuture.completedFuture(track);
    }

    return resolvedTrackFuture
        .thenCompose(
            resolvedTrack ->
                plugin
                    .ytDlp()
                    .downloadAudio(resolvedTrack, plugin.cache().rawDirectory())
                    .thenCompose(
                        raw ->
                            plugin
                                .ffmpeg()
                                .convert(raw, plugin.cache().audioDirectory())
                                .whenComplete((path, error) -> plugin.cache().deleteRawFile(raw)))
                    .thenApply(
                        path -> {
                          try {
                            plugin.cache().writeMetadata(track);
                          } catch (Exception e) {
                            throw new RuntimeException("Could not write track metadata", e);
                          }

                          return path;
                        }));
  }
}
