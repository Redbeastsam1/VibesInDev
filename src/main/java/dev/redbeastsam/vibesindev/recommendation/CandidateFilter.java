package dev.redbeastsam.vibesindev.recommendation;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Pure candidate filtering and quality evaluation rules for recommendation pipelines. */
public final class CandidateFilter {
  private CandidateFilter() {}

  private static final Pattern TITLE_BLACKLIST =
      Pattern.compile(
          "(?i)(?U)\\b(\\d+\\s*(hours?|hrs?)|1\\s*hour|full"
              + " album|compilation|playlist|mix\\b|reaction|tutorial|lesson|how"
              + " to (?:play|make|sing|learn|produce)|karaoke|loop|nonstop|jukebox|top \\d+)\\b");

  private static final Pattern VERSION_OR_LIVE =
      Pattern.compile(
          "(?i)(?U)\\b(live(?=\\s*(?:$|[)\\]]|at\\b|from\\b|in\\b|on\\b|concert\\b|version\\b|\\d{4}))|concert|session|acoustic|cover|remix|sped up|slowed|nightcore|8d|instrumental|stripped)\\b");

  private static final List<Pattern> VERSION_GROUPS =
      List.of("live(?=\\s*(?:$|[)\\]]|at\\b|from\\b|in\\b|on\\b|concert\\b|version\\b|\\d{4}))|concert|session", "acoustic|stripped", "cover", "remix", "instrumental",
              "sped up|nightcore", "slowed", "8d").stream()
          .map(group -> Pattern.compile("(?i)(?U)\\b(?:" + group + ")\\b"))
          .toList();

  public static boolean matchesBlacklist(String title) {
    if (title == null || title.isBlank()) return true;
    return TITLE_BLACKLIST.matcher(title).find();
  }

  public static boolean isVersionOrLive(String title) {
    if (title == null || title.isBlank()) return false;
    return VERSION_OR_LIVE.matcher(title).find();
  }

  private static boolean sharesVersionType(String candidateTitle, String seedTitle) {
    if (seedTitle == null || seedTitle.isBlank()) return false;
    for (Pattern pattern : VERSION_GROUPS) {
      if (pattern.matcher(candidateTitle).find() && pattern.matcher(seedTitle).find()) return true;
    }
    return false;
  }

  public static boolean isHardRejected(
      String title,
      long durationSeconds,
      RecommendationCandidate.Source source,
      long minDurationSeconds,
      long maxDurationSeconds) {
    if (title == null || title.isBlank() || matchesBlacklist(title)) {
      return true;
    }

    // Duration guardrails: allow 0 / unknown ONLY for Stream E (FAMILIAR) and Stream A
    // (SPOTIFY_ARTIST_TOP)
    if (durationSeconds <= 0) {
      return source != RecommendationCandidate.Source.FAMILIAR
          && source != RecommendationCandidate.Source.SPOTIFY_ARTIST_TOP;
    }
    return durationSeconds < minDurationSeconds || durationSeconds > maxDurationSeconds;
  }

  public static double evaluateQuality(
      String candidateTitle,
      String seedTitle,
      String uploaderOrChannel,
      List<String> reuploadChannels) {
    double quality = 1.0;

    if (uploaderOrChannel != null && !uploaderOrChannel.isBlank()) {
      String lowerChannel = uploaderOrChannel.toLowerCase(Locale.ROOT).trim();
      if (lowerChannel.endsWith("- topic") || lowerChannel.endsWith("vevo")) {
        quality += 0.1;
      } else if (reuploadChannels != null) {
        for (String pattern : reuploadChannels) {
          if (pattern != null
              && !pattern.isBlank()
              && lowerChannel.contains(pattern.toLowerCase(Locale.ROOT))) {
            quality -= 0.3;
            break;
          }
        }
      }
    }

    // Live / version soft penalty (halves quality if seed is not also that version)
    if (isVersionOrLive(candidateTitle)) {
      if (!sharesVersionType(candidateTitle, seedTitle)) {
        quality *= 0.5;
      }
    }

    return Math.max(0.05, Math.min(1.0, quality));
  }
}
