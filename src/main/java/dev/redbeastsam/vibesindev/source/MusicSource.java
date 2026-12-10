package dev.redbeastsam.vibesindev.source;

import dev.redbeastsam.vibesindev.model.Track;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

public interface MusicSource {
  boolean supports(String input);

  CompletableFuture<List<Track>> resolve(String input);

  static boolean matchesHttpDomain(String input, String... domains) {
    if (input == null) {
      return false;
    }
    String trimmed = input.trim();
    if (trimmed.isEmpty()) {
      return false;
    }
    URI uri;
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
    for (String domain : domains) {
      if (lowerHost.equals(domain) || lowerHost.endsWith("." + domain)) {
        return true;
      }
    }
    return false;
  }
}
