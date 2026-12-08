package dev.redbeastsam.vibesindev.source;

import dev.redbeastsam.vibesindev.audio.YtDlpManager;
import dev.redbeastsam.vibesindev.model.Track;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

public final class YouTubeSource implements MusicSource {
  private final YtDlpManager ytDlp;

  public YouTubeSource(YtDlpManager ytDlp) {
    this.ytDlp = ytDlp;
  }

  @Override
  public boolean supports(String input) {
    if (input == null) {
      return false;
    }
    String trimmed = input.trim();
    if (trimmed.isEmpty()) {
      return false;
    }
    final URI uri;
    try {
      uri = URI.create(trimmed);
    } catch (IllegalArgumentException e) {
      return false;
    }
    String scheme = uri.getScheme();
    if (scheme == null) {
      return false;
    }
    String lowerScheme = scheme.toLowerCase(Locale.ROOT);
    if (!lowerScheme.equals("http") && !lowerScheme.equals("https")) {
      return false;
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      return false;
    }
    String lowerHost = host.toLowerCase(Locale.ROOT);
    return matchesDomain(lowerHost, "youtube.com")
        || matchesDomain(lowerHost, "youtu.be")
        || matchesDomain(lowerHost, "music.youtube.com");
  }

  private static boolean matchesDomain(String host, String domain) {
    return host.equals(domain) || host.endsWith("." + domain);
  }

  @Override
  public CompletableFuture<List<Track>> resolve(String input) {
    return ytDlp.isPlaylistUrl(input)
        ? ytDlp.resolvePlaylist(input)
        : ytDlp.resolve(input).thenApply(List::of);
  }
}
