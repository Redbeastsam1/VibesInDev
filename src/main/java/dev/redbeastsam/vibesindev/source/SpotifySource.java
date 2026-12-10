package dev.redbeastsam.vibesindev.source;

import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

public final class SpotifySource implements MusicSource {
  private final SpotifyClient spotify;

  public SpotifySource(SpotifyClient spotify) {
    this.spotify = spotify;
  }

  @Override
  public boolean supports(String input) {
    if (input != null && input.trim().toLowerCase(Locale.ROOT).startsWith("spotify:")) {
      return true;
    }
    return MusicSource.matchesHttpDomain(input, "open.spotify.com");
  }

  @Override
  public CompletableFuture<List<Track>> resolve(String input) {
    if (input == null || input.isBlank()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException(
              "Unsupported Spotify URL. Use a track, playlist, or album URL."));
    }
    String lower = input.trim().toLowerCase(Locale.ROOT);
    if (lower.contains("/track/") || lower.contains(":track:")) {
      return spotify.resolveTrack(input).thenApply(List::of);
    }

    if (lower.contains("/playlist/") || lower.contains(":playlist:")) {
      return spotify.resolvePlaylist(input);
    }

    if (lower.contains("/album/") || lower.contains(":album:")) {
      return spotify.resolveAlbum(input);
    }

    return CompletableFuture.failedFuture(
        new IllegalArgumentException(
            "Unsupported Spotify URL. Use a track, playlist, or album URL."));
  }
}
