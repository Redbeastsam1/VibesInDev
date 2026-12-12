# Changelog

All notable changes to **VibesInDev** since `v1.0.4` are documented in this file.

## [1.0.5] - 2026-12-12

### Recommendation Engine v2 Default & Upgrades
- **v2 Unconditional Default**: Removed legacy v1 recommendation scoring (`scoreAndPickBestLegacy`, `isEngineV2Enabled`) and rollout gating (`recommendations.engine-v2`, `recommendations.engine-v2-rollout-percent`, `recommendations.rollout`). Recommendation Engine v2 now powers all solo and party autoplay sessions unconditionally.
- **Upgraded Config Defaults (`config.yml`)**: Enabled `recommendations.exploration.adaptive: true`, `recommendations.ranker.weights-file: "ranker_weights.json"`, `recommendations.ranker.auto-train: true`, `recommendations.ranker.shadow: false`, `recommendations.ranker.min-labeled-outcomes: 500`, and `recommendations.context.enabled: true`.
- **YouTube Discovery Fallback & Provider Concurrency**: Added `YtDlpManager.searchTracks` (`ytsearch` queries), `artist_relations` expansion, a 30-minute discovery cache (`ytDiscoveryCache`), and per-provider concurrency permits (`max-concurrent-per-provider`) so servers without Spotify credentials still get rich genre and related-artist discovery.
- **Smart Familiar Pre-Selection & Relaxation Guard**: Replaced pure random shuffling in `fetchFamiliarCandidates` with relevance-guided pre-selection before applying `familiar-cap`, included `DISCOVERY` candidates in `similarPool`, and guarded level 4 duration relaxation when eligible candidates are already available.
- **Early-Skip Session Steering**: Added `SessionContext.recordEarlySkip` (decayed skipped-genre centroid + artist/genre penalties in `calculateContinuity`) wired into `SKIPPED_EARLY` and `recordDislike` outcomes in `RecommendationManager`.
- **In-JVM Learned Ranker Training**: Added IPS-weighted SGD logistic regression training (`LearnedRanker.trainFromSamples`, `LearnedRanker.TrainingResult`) with L2 regularization, hot-reload, atomic JSON weight persistence, 6-hour cooldown background auto-training (`RecommendationManager.maybeAutoTrainRankerAsync`), and `/music rec train` (`AdminCommandHandler` / `MusicCommand`) plus ranker status in `/music rec stats`.

### Storage, Concurrency & Audio Energy Pipeline
- **SQLite Cold-Open Fix (`SqliteConnectionPool`)**: Added `openLock` with bounded retries (`MAX_OPEN_ATTEMPTS = 5`) to eliminate concurrent Windows SQLite initialization `Access is denied` failures.
- **Batched Feature & Sample Queries**: Added `getTrackFeaturesBatch(Collection<String>)` and `getLabeledTrainingSamples(int windowDays, int limit)` (`TrackCache.TrainingSample`) in `RecommendationDao` / `TrackCache`.
- **Non-Blocking Audio Energy Extraction**: Added `FFmpegManager.measureEnergy` (`parseMeanVolumeDb`, `mapMeanVolumeDbToEnergy`) running asynchronously after track conversion in `TrackPreparationCoordinator` to populate audio energy features for recommendations.

### Codebase Refactoring & Playback Fixes (since `v1.0.4`)
- **Boilerplate Consolidation (`66875f2`)**: Reduced codebase size by `-4,403` net lines across 64 server and client files via shared utilities (`AsyncTaskTracker`, `BaseMenu`, `GuiUtils`, `TrackDeck`, `MusicSource`, `ProcessRunner`).
- **Seek State Fix (`PlaybackSession`)**: Cleared `pausedAt` when entering `PLAYING` with uninitialized start time and anchored `pausedAt` when seeking while not playing.

### Documentation & Tests
- Updated `README.md` and `client/README.md` for `v1.0.5`, `/music rec <stats [days]|train>`, and `/music nowplaying`.
- Added/updated unit tests covering `FFmpegEnergyTest`, `RecommendationDaoBatchTest`, `SqliteConnectionPoolTest`, `SessionContextTest`, `LearnedRankerTrainerTest`, `RecommendationEngineUpgradesTest`, `RolloutGatingTest`, and `RecommendationConfigWiringTest`.

[1.0.5]: https://github.com/Redbeastsam1/VibesInDev/compare/v1.0.4...v1.0.5
