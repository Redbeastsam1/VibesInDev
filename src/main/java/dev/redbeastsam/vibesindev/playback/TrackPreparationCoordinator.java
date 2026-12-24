package dev.redbeastsam.vibesindev.playback;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.util.ProcessRunner;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates asynchronous track preparation (cache validation, lazy Spotify resolution, download,
 * FFmpeg conversion, metadata persistence, and deduplication/cancellation of in-flight jobs).
 */
public final class TrackPreparationCoordinator {
  private static final UUID ANONYMOUS_PRELOAD_OWNER = new UUID(0L, 0L);

  private final VibesInDevPlugin plugin;
  private final ConcurrentHashMap<String, CompletableFuture<Path>> activePreparations =
      new ConcurrentHashMap<>();
  private final Set<String> measuringFeatures = ConcurrentHashMap.newKeySet();
  private final ConcurrentHashMap<String, Set<UUID>> preloadOwners = new ConcurrentHashMap<>();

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
        Path cachedPath = plugin.cache().audio(track.id());
        scheduleFeatureMeasurement(track.id(), cachedPath);
        return CompletableFuture.completedFuture(cachedPath);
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

  /**
   * Triggers or joins background preload preparation on behalf of {@code ownerId}, protecting the
   * in-flight job from cancellation if another player/party stops.
   */
  public void preloadIfNeeded(Track track, UUID ownerId) {
    if (track == null || plugin.cache().hasAudio(track.id())) {
      return;
    }
    UUID effectiveOwner = (ownerId != null) ? ownerId : ANONYMOUS_PRELOAD_OWNER;
    preloadOwners
        .computeIfAbsent(track.id(), ignored -> ConcurrentHashMap.newKeySet())
        .add(effectiveOwner);

    CompletableFuture<Path> prep = activePreparations.get(track.id());
    if (prep == null) {
      prep = prepareTrack(track);
    }
    prep.whenComplete((path, error) -> removePreloadOwner(track.id(), effectiveOwner));
  }

  /** Unregisters {@code ownerId} as a preload owner for {@code trackId}. */
  public void clearPreloadOwner(UUID ownerId, String trackId) {
    if (ownerId == null || trackId == null) {
      return;
    }
    removePreloadOwner(trackId, ownerId);
  }

  /**
   * Unregisters {@code ownerId} from all tracked preloads and returns the track IDs that were
   * previously owned by {@code ownerId}.
   */
  public List<String> clearPreloadOwner(UUID ownerId) {
    if (ownerId == null) {
      return List.of();
    }
    List<String> affected = new ArrayList<>();
    for (var entry : preloadOwners.entrySet()) {
      String trackId = entry.getKey();
      Set<UUID> owners = entry.getValue();
      if (owners.remove(ownerId)) {
        affected.add(trackId);
        if (owners.isEmpty()) {
          preloadOwners.remove(trackId, owners);
        }
      }
    }
    return affected;
  }

  private void removePreloadOwner(String trackId, UUID ownerId) {
    Set<UUID> owners = preloadOwners.get(trackId);
    if (owners != null && owners.remove(ownerId) && owners.isEmpty()) {
      preloadOwners.remove(trackId, owners);
    }
  }

  /**
   * Cancels an in-flight preparation for {@code trackId} if no active session still needs it.
   *
   * @param trackId track identifier to check
   * @param sessions current playback sessions across solo players and parties
   */
  public void cancelPreparationIfNotNeeded(String trackId, Collection<PlaybackSession> sessions) {
    cancelPreparationIfNotNeeded(trackId, sessions, Set.of());
  }

  /**
   * Cancels an in-flight preparation for {@code trackId} if no active session, preload owner, or
   * protected track ID still needs it.
   */
  public void cancelPreparationIfNotNeeded(
      String trackId, Collection<PlaybackSession> sessions, Collection<String> protectedTrackIds) {
    if (trackId == null) {
      return;
    }

    Set<UUID> owners = preloadOwners.get(trackId);
    boolean hasPreloadOwner = owners != null && !owners.isEmpty();
    boolean isProtected = protectedTrackIds != null && protectedTrackIds.contains(trackId);
    boolean neededBySession =
        sessions != null
            && sessions.stream()
                .anyMatch(
                    s ->
                        s != null
                            && s.getTrack() != null
                            && trackId.equals(s.getTrack().id())
                            && (s.getState() == PlaybackState.PREPARING
                                || s.getState() == PlaybackState.PLAYING
                                || s.getState() == PlaybackState.PAUSED));

    if (!hasPreloadOwner && !isProtected && !neededBySession) {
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
    AtomicBoolean cancelled = new AtomicBoolean(false);
    List<CompletableFuture<?>> stages = new CopyOnWriteArrayList<>();

    CompletableFuture<Track> resolvedTrackFuture;
    if (track.sourceUrl() != null && track.sourceUrl().startsWith("spotify-lazy:")) {
      CompletableFuture<Track> searchFuture =
          plugin
              .ytDlp()
              .searchAndResolve(track.title(), track.artist(), track.durationSeconds());
      stages.add(searchFuture);
      resolvedTrackFuture =
          searchFuture.thenApply(
              realTrack ->
                  new Track(
                      track.id(), // Keep the Spotify ID so caching works correctly
                      track.title(),
                      track.artist(),
                      track.durationSeconds(),
                      realTrack.sourceUrl() // use YouTube URL for downloading
                      ));
      stages.add(resolvedTrackFuture);
    } else {
      resolvedTrackFuture = CompletableFuture.completedFuture(track);
    }

    CompletableFuture<Path> pipeline =
        resolvedTrackFuture.thenCompose(
            resolvedTrack -> {
              if (cancelled.get()) {
                return CompletableFuture.failedFuture(
                    new CancellationException("Preparation cancelled"));
              }
              CompletableFuture<Path> downloadFuture =
                  plugin.ytDlp().downloadAudio(resolvedTrack, plugin.cache().rawDirectory());
              stages.add(downloadFuture);
              if (cancelled.get()) {
                downloadFuture.cancel(true);
                return CompletableFuture.failedFuture(
                    new CancellationException("Preparation cancelled"));
              }
              return downloadFuture
                  .thenCompose(
                      raw -> {
                        if (cancelled.get()) {
                          plugin.cache().deleteRawFile(raw);
                          return CompletableFuture.failedFuture(
                              new CancellationException("Preparation cancelled"));
                        }
                        CompletableFuture<Path> convertFuture =
                            plugin.ffmpeg().convert(raw, plugin.cache().audioDirectory());
                        stages.add(convertFuture);
                        if (cancelled.get()) {
                          convertFuture.cancel(true);
                          plugin.cache().deleteRawFile(raw);
                          return CompletableFuture.failedFuture(
                              new CancellationException("Preparation cancelled"));
                        }
                        return convertFuture.whenComplete(
                            (path, error) -> plugin.cache().deleteRawFile(raw));
                      })
                  .thenApply(
                      path -> {
                        if (cancelled.get()) {
                          throw new CancellationException("Preparation cancelled");
                        }
                        try {
                          plugin.cache().writeMetadata(track);
                        } catch (Exception e) {
                          throw new RuntimeException("Could not write track metadata", e);
                        }

                        scheduleFeatureMeasurement(track.id(), path);
                        return path;
                      });
            });

    pipeline.whenComplete(
        (path, error) -> {
          if (pipeline.isCancelled() || error instanceof CancellationException) {
            cancelled.set(true);
            for (CompletableFuture<?> stage : stages) {
              if (stage != null && !stage.isDone()) {
                stage.cancel(true);
              }
            }
          }
        });

    return pipeline;
  }

  private void scheduleFeatureMeasurement(String trackId, Path path) {
    if (trackId == null || path == null || !measuringFeatures.add(trackId)) return;
    // Even the cache read is off the playback path. Concurrent requests share the same analysis.
    CompletableFuture.supplyAsync(() -> plugin.cache().getTrackFeatures(trackId))
        .thenCompose(existing -> {
          // A full measurement may have no reliable pulse. Don't repeat it on every play.
          if (existing != null && existing.energy() != null && existing.loudness() != null
              && existing.dynamicRange() != null && existing.activity() != null) {
            return CompletableFuture.completedFuture(null);
          }
          return plugin.ffmpeg().measureFeatures(path).thenAccept(features -> {
            if (features == null) return;
            // Nulls preserve previously populated fields in the SQLite upsert.
            plugin.cache().saveTrackFeatures(trackId,
                existing == null || existing.loudness() == null ? features.loudness() : null,
                existing == null || existing.dynamicRange() == null ? features.dynamicRange() : null,
                existing == null || existing.bpm() == null ? features.bpm() : null,
                existing == null || existing.energy() == null ? features.energy() : null,
                existing == null || existing.activity() == null ? features.activity() : null);
          });
        })
        .whenComplete((ignored, error) -> measuringFeatures.remove(trackId));
  }
}
