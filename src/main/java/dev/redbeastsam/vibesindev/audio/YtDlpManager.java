package dev.redbeastsam.vibesindev.audio;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.util.ProcessRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class YtDlpManager {
  private static final String PRINT_FORMAT =
      "%(id)s\t%(title)s\t%(artist,uploader)s\t%(duration)s\t%(webpage_url)s";
  private static final String[][] PENALTIES = {
    {"translation", "700"},
    {"translated", "700"},
    {"terjemahan", "700"},
    {"reaction", "1200"},
    {"slowed", "500"},
    {"reverb", "500"},
    {"8d audio", "500"},
    {"bass boosted", "500"},
    {"cover", "600"},
    {"karaoke", "500"},
    {"instrumental", "500"},
    {"live", "350"},
    {"compilation", "1200"},
    {"full album", "1200"},
    {"mashup", "700"},
    {"edit", "500"},
    {"amv", "500"},
    {"clip", "400"},
    {"scene", "500"},
    {"fight", "600"},
    {"gameplay", "800"},
    {"montage", "600"},
    {"tiktok", "300"}
  };

  private final VibesInDevPlugin plugin;
  private final String executable;
  private final Duration timeout;
  private final ExecutorService resolutionExecutor;
  private final ExecutorService downloadExecutor;

  public YtDlpManager(VibesInDevPlugin plugin) {
    this.plugin = plugin;
    this.executable = plugin.getConfig().getString("tools.yt-dlp", "yt-dlp");
    this.timeout =
        Duration.ofSeconds(plugin.getConfig().getLong("tools.process-timeout-seconds", 300));
    int maxDlp = plugin.getConfig().getInt("limits.max-concurrent-downloads", 2);
    this.resolutionExecutor = Executors.newFixedThreadPool(maxDlp);
    this.downloadExecutor = Executors.newFixedThreadPool(maxDlp);
  }

  public void shutdown() {
    resolutionExecutor.shutdownNow();
    downloadExecutor.shutdownNow();
  }

  /** Returns the yt-dlp base args common to all invocations (includes optional cookies). */
  private List<String> baseArgs(String... extra) {
    List<String> args = new ArrayList<>();
    args.add(executable);
    args.add("--no-update");
    args.add("--ignore-config");
    args.add("--no-warnings");
    args.add("--encoding");
    args.add("utf-8");

    // Cookie support — lets yt-dlp bypass age restrictions and rate limits
    String cookiesFromBrowser = plugin.getConfig().getString("tools.cookies-from-browser", "");
    String cookiesFile = plugin.getConfig().getString("tools.cookies-file", "");

    if (!cookiesFromBrowser.isBlank()) {
      args.add("--cookies-from-browser");
      args.add(cookiesFromBrowser.trim());
    } else if (!cookiesFile.isBlank()) {
      args.add("--cookies");
      args.add(cookiesFile.trim());
    }

    Collections.addAll(args, extra);
    return args;
  }

  private ProcessRunner.Result executeYtDlp(
      List<String> args, String errorPrefix, boolean countFailure)
      throws IOException, InterruptedException {
    ProcessRunner.Result result = ProcessRunner.run(args, timeout);
    if (result.exitCode() != 0) {
      if (countFailure) {
        plugin.metrics().incrementYtDlpFailures();
      }
      throw new IllegalStateException(errorPrefix + ": " + ProcessRunner.cleanError(result));
    }
    return result;
  }

  public CompletableFuture<Track> resolve(String input) {
    return ProcessRunner.supplyCancellable(
        resolutionExecutor,
        () -> {
          ProcessRunner.Result result =
              executeYtDlp(
                  baseArgs("--no-playlist", "--print", PRINT_FORMAT, "--", input),
                  "yt-dlp resolve failed",
                  true);

          String line =
              result
                  .stdout()
                  .lines()
                  .filter(s -> !s.isBlank())
                  .findFirst()
                  .orElseThrow(
                      () -> new IllegalStateException("yt-dlp returned no track information"));

          if (line.split("\t", 5).length < 5) {
            throw new IllegalStateException("Unexpected yt-dlp output: " + line);
          }

          Track track = parseTrack(line, 5, true, input);
          if (track == null) {
            throw new IllegalStateException("yt-dlp did not return a track id");
          }

          checkDuration(track.durationSeconds());
          return track;
        },
        "Could not run yt-dlp");
  }

  public CompletableFuture<List<Track>> resolvePlaylist(String input) {
    return ProcessRunner.supplyCancellable(
        resolutionExecutor,
        () -> {
          ProcessRunner.Result result =
              executeYtDlp(
                  baseArgs("--flat-playlist", "--print", PRINT_FORMAT, "--", input),
                  "yt-dlp playlist resolve failed",
                  true);

          List<Track> tracks = new ArrayList<>();
          for (String line : result.stdout().split("\\R")) {
            if (line.isBlank()) continue;
            Track track = parseTrack(line, 5, true, null);
            if (track == null) continue;
            checkDuration(track.durationSeconds());
            tracks.add(track);
          }

          if (tracks.isEmpty()) {
            throw new IllegalStateException("No tracks were found in the playlist.");
          }
          return tracks;
        },
        "Could not read playlist with yt-dlp");
  }

  /**
   * Resolves a YouTube Radio Mix playlist (RD{id}) to a list of candidate tracks.
   *
   * <p>Uses {@code --flat-playlist} so this is fast (~2 seconds) — it only fetches metadata, not
   * audio. Skip the seed and allow room for repeated artists and filtered versions.
   *
   * @param radioUrl full YouTube Radio Mix URL: {@code
   *     https://www.youtube.com/watch?v={id}&list=RD{id}}
   * @param recentIds IDs of recently played tracks (retained for signature compatibility)
   * @return future resolving to an ordered list of candidate {@link Track} objects
   */
  public CompletableFuture<List<Track>> resolveRadioMix(
      String radioUrl, java.util.Set<String> recentIds) {
    int count = Math.clamp(
        plugin.getConfig().getInt("recommendations.candidate-pool.radio-limit", 20), 1, 40);
    return ProcessRunner.supplyCancellable(
        resolutionExecutor,
        () -> {
          ProcessRunner.Result result =
              executeYtDlp(
                  baseArgs(
                      "--flat-playlist",
                      "--playlist-items",
                      "2-" + (count + 1),
                      "--print",
                      PRINT_FORMAT,
                      "--",
                      radioUrl),
                  "yt-dlp radio mix failed",
                  false);

          List<Track> tracks = new ArrayList<>();
          for (String line : result.stdout().split("\\R")) {
            if (line.isBlank()) continue;
            Track track = parseTrack(line, 4, true, null);
            if (track != null) {
              // Do NOT enforce duration check here; the scorer/filter will handle it
              tracks.add(track);
            }
          }
          return tracks;
        },
        "Could not resolve YouTube radio mix");
  }

  public CompletableFuture<Track> searchAndResolve(
      String title, String artist, long targetDurationSeconds) {
    if ((title == null || title.isBlank()) && (artist == null || artist.isBlank())) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Search title/artist cannot be empty."));
    }

    return ProcessRunner.supplyCancellable(
        resolutionExecutor,
        () -> {
          String cleanTitle = (title != null) ? title.trim() : "";
          String cleanArtist = (artist != null) ? artist.trim() : "";

          String query;
          if (!cleanArtist.isBlank() && !cleanTitle.isBlank()) {
            String primaryArtist = cleanArtist.split("[,&]|\\bfeat\\b|\\bft\\b")[0].trim();
            query = primaryArtist + " " + cleanTitle + " Audio";
          } else if (!cleanTitle.isBlank()) {
            query = cleanTitle + " Audio";
          } else {
            query = cleanArtist;
          }

          ProcessRunner.Result result =
              executeYtDlp(
                  baseArgs(
                      "--no-playlist",
                      "--flat-playlist",
                      "--print",
                      PRINT_FORMAT,
                      "--",
                      "ytsearch8:" + query),
                  "yt-dlp resolve failed",
                  true);

          Track bestMatch = null;
          int bestScore = Integer.MIN_VALUE;

          for (String line : result.stdout().split("\\R")) {
            if (line.isBlank()) continue;
            Track cand = parseTrack(line, 5, true, null);
            if (cand == null) continue;

            int score =
                scoreCandidate(
                    cand.title(),
                    cand.artist(),
                    cand.durationSeconds(),
                    cleanTitle,
                    cleanArtist,
                    targetDurationSeconds);
            if (score > bestScore) {
              bestScore = score;
              bestMatch = cand;
            }
          }

          if (bestMatch == null) {
            throw new IllegalStateException("yt-dlp returned no track information for: " + query);
          }

          plugin
              .getLogger()
              .info(
                  "[VibesInDev] Selected best audio match: "
                      + bestMatch.title()
                      + " ("
                      + bestMatch.durationSeconds()
                      + "s) [Score: "
                      + bestScore
                      + "] for "
                      + cleanArtist
                      + " - "
                      + cleanTitle);

          checkDuration(bestMatch.durationSeconds());
          return bestMatch;
        },
        "Could not run yt-dlp");
  }

  private int scoreCandidate(
      String title,
      String uploader,
      long duration,
      String targetTitle,
      String targetArtist,
      long targetDuration) {
    int score = 1000;
    String tLower = title.toLowerCase(Locale.ROOT);
    String uLower = uploader.toLowerCase(Locale.ROOT);
    String targetTLower = (targetTitle != null) ? targetTitle.toLowerCase(Locale.ROOT) : "";
    String targetALower = (targetArtist != null) ? targetArtist.toLowerCase(Locale.ROOT) : "";

    // 1. Title keyword matching
    if (!targetTLower.isBlank()) {
      String[] words = targetTLower.split("\\W+");
      List<String> validWords = new ArrayList<>();
      for (String w : words) {
        if (w.length() >= 2) validWords.add(w);
      }
      if (!validWords.isEmpty()) {
        int matched = 0;
        for (String w : validWords) {
          if (tLower.contains(w)) matched++;
        }
        double ratio = (double) matched / validWords.size();
        if (ratio >= 0.99) {
          score += 350;
        } else if (ratio >= 0.5) {
          score += 150;
        } else {
          score -= 600;
        }
      }
    }

    // 2. Primary artist match
    if (!targetALower.isBlank()) {
      String primaryArtist = targetALower.split("[,&]|\\bfeat\\b|\\bft\\b")[0].trim();
      String[] aWords = primaryArtist.split("\\W+");
      boolean artistFound = false;
      for (String w : aWords) {
        if (w.length() >= 2 && (uLower.contains(w) || tLower.contains(w))) {
          artistFound = true;
          break;
        }
      }
      if (artistFound) {
        if (uLower.contains(primaryArtist)) {
          score += 250;
        } else {
          score += 150;
        }
      }
    }

    // 3. YouTube Music Topic channel bonus
    if (uLower.endsWith(" - topic") || uLower.contains("topic")) {
      score += 350;
    }

    // 4. Official Audio / Video bonus
    if (tLower.contains("official audio")
        || tLower.contains("áudio oficial")
        || tLower.contains("audio oficial")
        || tLower.contains("full audio")
        || tLower.contains("official track")) {
      score += 250;
    } else if (tLower.contains("official music video")
        || tLower.contains("official video")
        || tLower.contains("clip officiel")
        || tLower.contains("music video")) {
      score += 180;
    } else if (tLower.contains("audio")
        || tLower.contains("lyrics")
        || tLower.contains("lyric video")
        || tLower.contains("letra")) {
      score += 100;
    }

    // 5. Negative keywords (unless asked for in target title)
    for (String[] p : PENALTIES) {
      String word = p[0];
      int penalty = Integer.parseInt(p[1]);
      if (tLower.contains(word) && !targetTLower.contains(word)) {
        score -= penalty;
      }
    }

    // 6. Duration difference scoring
    if (targetDuration > 0 && duration > 0) {
      long diff = Math.abs(duration - targetDuration);
      if (diff <= 3) {
        score += 200;
      } else if (diff <= 8) {
        score += 120;
      } else if (diff <= 15) {
        score += 60;
      } else if (diff <= 30) {
        score += 0;
      } else if (diff <= 60) {
        score -= 250;
      } else {
        score -= Math.min(1500, (int) diff * 12);
      }
    }

    return score;
  }

  public boolean isPlaylistUrl(String input) {
    if (input == null || input.isBlank()) {
      return false;
    }

    String lower = input.toLowerCase();

    return lower.contains("list=") || lower.contains("/sets/") || lower.contains("/playlist/");
  }

  public CompletableFuture<Path> downloadAudio(Track track, Path outputDirectory) {
    return ProcessRunner.supplyCancellable(
        downloadExecutor,
        () -> {
          String safeId = null;
          boolean completed = false;
          try {
            Files.createDirectories(outputDirectory);

            safeId = TrackCache.sanitizeFileId(track.id());
            Path normalizedOutputDir = outputDirectory.normalize();
            Path template = normalizedOutputDir.resolve(safeId + ".%(ext)s").normalize();
            if (!template.startsWith(normalizedOutputDir)) {
              throw new IllegalArgumentException(
                  "Track id escapes output directory: " + track.id());
            }

            executeYtDlp(
                baseArgs(
                    "--no-playlist",
                    "-f",
                    "bestaudio/best",
                    "--no-part",
                    "-o",
                    template.toString(),
                    "--",
                    track.sourceUrl()),
                "yt-dlp download failed",
                true);

            String expectedPrefix = safeId + ".";
            try (var files = Files.list(outputDirectory)) {
              Path path =
                  files
                      .filter(Files::isRegularFile)
                      .filter(p -> p.getFileName().toString().startsWith(expectedPrefix))
                      .filter(p -> !p.getFileName().toString().endsWith(".part"))
                      .findFirst()
                      .orElseThrow(
                          () ->
                              new IllegalStateException(
                                  "yt-dlp completed but no downloaded file was found."));
              if (Files.size(path) == 0) {
                throw new IllegalStateException("yt-dlp completed but downloaded file was empty.");
              }
              completed = true;
              return path;
            }
          } finally {
            if (!completed) {
              cleanupPartialDownloads(outputDirectory, safeId);
            }
          }
        },
        "Could not download audio with yt-dlp");
  }

  private static void cleanupPartialDownloads(Path outputDirectory, String safeId) {
    if (outputDirectory == null || safeId == null || !Files.isDirectory(outputDirectory)) {
      return;
    }
    String prefix = safeId + ".";
    try (var files = Files.list(outputDirectory)) {
      for (Path file : files.toList()) {
        if (Files.isRegularFile(file) && file.getFileName().toString().startsWith(prefix)) {
          Files.deleteIfExists(file);
        }
      }
    } catch (IOException ignored) {
    }
  }

  public CompletableFuture<Track> search(String query) {
    String trimmed = query == null ? "" : query.trim();

    if (trimmed.isBlank()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Search query cannot be empty."));
    }

    return resolve("ytsearch1:" + trimmed);
  }

  public CompletableFuture<List<Track>> searchTracks(String query, int limit) {
    if (query == null || query.isBlank()) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }

    String trimmedQuery = query.trim();
    int clampedLimit = Math.max(1, Math.min(20, limit));

    return ProcessRunner.supplyCancellable(
        resolutionExecutor,
        () -> {
          try {
            ProcessRunner.Result result =
                executeYtDlp(
                    baseArgs(
                        "--no-playlist",
                        "--flat-playlist",
                        "--print",
                        PRINT_FORMAT,
                        "--",
                        "ytsearch" + clampedLimit + ":" + trimmedQuery),
                    "yt-dlp search failed",
                    false);

            List<Track> tracks = new ArrayList<>();
            for (String line : result.stdout().split("\\R")) {
              if (line.isBlank()) continue;
              Track track = parseTrack(line, 5, true, null);
              if (track != null) {
                tracks.add(track);
              }
            }
            return tracks;
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
          } catch (Exception e) {
            if (plugin != null && plugin.getLogger() != null) {
              plugin
                  .getLogger()
                  .warning(
                      "[VibesInDev] yt-dlp searchTracks failed for '"
                          + trimmedQuery
                          + "': "
                          + e.getMessage());
            }
            return Collections.emptyList();
          }
        },
        "Could not search tracks with yt-dlp");
  }

  private void checkDuration(long duration) {
    long maxDuration = plugin.getConfig().getLong("limits.max-track-duration-seconds", 3600);

    if (duration <= 0) {
      return;
    }

    if (maxDuration > 0 && duration > maxDuration) {
      throw new IllegalStateException(
          "Track is too long. Maximum duration is " + maxDuration + " seconds.");
    }
  }

  private static Track parseTrack(
      String line, int minParts, boolean hasUploader, String exactUrlFallback) {
    String[] parts = line.split("\t", hasUploader ? 5 : 4);
    if (parts.length < minParts) {
      return null;
    }
    String id = orDefault(parts[0], null);
    if (id == null) {
      return null;
    }
    String title = orDefault(parts[1], id);
    String uploader = hasUploader ? orDefault(parts[2], "Unknown") : "Unknown";
    long duration = parseDuration(parts[hasUploader ? 3 : 2].trim());
    String rawUrl = hasUploader ? (parts.length >= 5 ? parts[4] : "") : parts[3];
    String fallbackUrl =
        exactUrlFallback != null ? exactUrlFallback : "https://www.youtube.com/watch?v=" + id;
    return new Track(id, title, uploader, duration, orDefault(rawUrl, fallbackUrl));
  }

  private static boolean isMissing(String value) {
    return value == null
        || value.isBlank()
        || value.equalsIgnoreCase("NA")
        || value.equalsIgnoreCase("none");
  }

  private static String orDefault(String value, String fallback) {
    String trimmed = (value == null) ? "" : value.trim();
    return isMissing(trimmed) ? fallback : trimmed;
  }

  private static long parseDuration(String value) {
    if (isMissing(value)) {
      return 0;
    }

    try {
      return Math.round(Double.parseDouble(value));
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }
}
