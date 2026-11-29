package dev.redbeastsam.vibesindev.spotify;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.audio.YtDlpManager;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.recommendation.PlayerTasteProfile;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

public final class SpotifyClient {
  public record UserSession(String accessToken, String refreshToken, long expiresAt) {}

  public record PendingState(UUID playerUuid, long expiresAt) {}

  public record SpotifyArtistSummary(String id, String name, List<String> genres) {}

    private static final String ACCOUNTS_URL = "https://accounts.spotify.com";
  private static final String API_URL = "https://api.spotify.com/v1";

  private final VibesInDevPlugin plugin;

  @SuppressWarnings("unused")
  private final YtDlpManager ytDlp;
  private final HttpClient http;
  private final SpotifyHttp spotifyHttp = new SpotifyHttp();
  private static final Map<String, String> KNOWN_ARTIST_IDS = new ConcurrentHashMap<>();

  public static void registerKnownArtist(String artistName, String artistId) {
    if (artistName != null && artistId != null && !artistName.isBlank() && !artistId.isBlank()) {
      KNOWN_ARTIST_IDS.put(
          dev.redbeastsam.vibesindev.recommendation.ArtistNames.normalize(artistName), artistId);
    }
  }

  public String getKnownArtistId(String artistName) {
    if (artistName == null || artistName.isBlank()) return null;
    return KNOWN_ARTIST_IDS.get(
        dev.redbeastsam.vibesindev.recommendation.ArtistNames.normalize(artistName));
  }

  public static String getKnownArtistIdStatic(String artistName) {
    if (artistName == null || artistName.isBlank()) return null;
    return KNOWN_ARTIST_IDS.get(
        dev.redbeastsam.vibesindev.recommendation.ArtistNames.normalize(artistName));
  }

  public static void clearKnownArtistIds() {
    KNOWN_ARTIST_IDS.clear();
  }

  private final String clientId;
  private final String clientSecret;
  private final String redirectUri;
  private final String market;
  private final SpotifyTokenStore tokenStore;
  private final SpotifyAuthServer authServer;

  public SpotifyClient(VibesInDevPlugin plugin, YtDlpManager ytDlp) {
    this.plugin = plugin;
    this.ytDlp = ytDlp;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    clientId = plugin.getConfig().getString("spotify.client-id", "");
    clientSecret = plugin.getConfig().getString("spotify.client-secret", "");

    redirectUri =
        plugin.getConfig().getString("spotify.redirect-uri", "http://127.0.0.1:8888/callback");

    market = plugin.getConfig().getString("spotify.market", "IN");
    File usersDir = new File(plugin.getDataFolder(), "spotify_users");

    if (!usersDir.exists()) {
      usersDir.mkdirs();
    }

    this.tokenStore = new SpotifyTokenStore(plugin, http, usersDir, clientId, clientSecret);
    this.authServer =
        new SpotifyAuthServer(
            plugin, http, tokenStore, clientId, clientSecret, redirectUri, this::syncTasteProfile);

    this.tokenStore.loadAllUserSessions();
  }


  public boolean isConfigured() {
    return tokenStore.isConfigured();
  }

  public void loadAllUserSessions() {
    tokenStore.loadAllUserSessions();
  }

  public void saveUserSession(UUID playerUuid, UserSession session) {
    tokenStore.saveUserSession(playerUuid, session);
  }

  public boolean logoutPlayer(UUID playerUuid) {
    return tokenStore.logoutPlayer(playerUuid);
  }

  public boolean hasUserAuthorization(UUID playerUuid) {
    return tokenStore.hasUserAuthorization(playerUuid);
  }

  public boolean hasUserAuthorization() {
    return tokenStore.hasUserAuthorization();
  }

  public String beginLogin() {
    return authServer.beginLogin();
  }

  public String beginLogin(Player player) {
    return authServer.beginLogin(player);
  }

  public CompletableFuture<String> exchangeCodeForPlayer(Player player, String rawCodeInput) {
    return authServer.exchangeCodeForPlayer(player, rawCodeInput);
  }

  public CompletableFuture<String> getUserToken(UUID playerUuid) {
    return tokenStore.getUserToken(playerUuid);
  }

  private CompletableFuture<String> getUserToken() {
    return tokenStore.getUserToken();
  }

  private CompletableFuture<String> getClientToken() {
    return tokenStore.getClientToken();
  }

  public static dev.redbeastsam.vibesindev.model.Track parseTrack(com.google.gson.JsonObject tr) {
    return SpotifyJson.parseTrack(tr);
  }

  public void shutdown() {
    authServer.shutdown();
  }
  public CompletableFuture<Track> resolveTrack(String input) {
    return getTrackId(input)
        .thenCompose(this::getTrack)
        .thenApply(
            track ->
                new Track(
                    track.id(),
                    track.title(),
                    track.artist(),
                    track.durationSeconds(),
                    "spotify-lazy:"
                        + track.artist()
                        + " - "
                        + track.title()
                        + "::"
                        + track.durationSeconds()));
  }

  public CompletableFuture<List<Track>> resolvePlaylist(String input) {
    if (!isConfigured()) {
      return CompletableFuture.failedFuture(
          new IllegalStateException(
              "Spotify is not configured. Add client-id and client-secret to config.yml."));
    }

    String playlistId = SpotifyJson.extractId(input, "/playlist/");

    return getPlaylistItems(playlistId)
        .thenCompose(
            items -> {
              if (items.isEmpty()) {
                return CompletableFuture.completedFuture(List.of());
              }

              int maxTracks = plugin.getConfig().getInt("spotify.playlists.max-tracks", 500);

              if (items.size() > maxTracks) {
                items = items.subList(0, maxTracks);
              }

              List<Track> lazyTracks = new ArrayList<>();

              for (SpotifyTrack item : items) {
                lazyTracks.add(
                    new Track(
                        item.id(),
                        item.title(),
                        item.artist(),
                        item.durationSeconds(),
                        "spotify-lazy:"
                            + item.artist()
                            + " - "
                            + item.title()
                            + "::"
                            + item.durationSeconds()));
              }

              return CompletableFuture.completedFuture(lazyTracks);
            });
  }

  public CompletableFuture<List<Track>> resolveAlbum(String input) {
    if (!isConfigured()) {
      return CompletableFuture.failedFuture(
          new IllegalStateException(
              "Spotify is not configured. Add client-id and client-secret to config.yml."));
    }

    String albumId = SpotifyJson.extractId(input, "/album/");

    return getAlbumItems(albumId)
        .thenCompose(
            items -> {
              if (items.isEmpty()) {
                return CompletableFuture.completedFuture(List.of());
              }

              int maxTracks = plugin.getConfig().getInt("spotify.playlists.max-tracks", 500);

              if (items.size() > maxTracks) {
                items = items.subList(0, maxTracks);
              }

              List<Track> lazyTracks = new ArrayList<>();

              for (SpotifyTrack item : items) {
                lazyTracks.add(
                    new Track(
                        item.id(),
                        item.title(),
                        item.artist(),
                        item.durationSeconds(),
                        "spotify-lazy:"
                            + item.artist()
                            + " - "
                            + item.title()
                            + "::"
                            + item.durationSeconds()));
              }

              return CompletableFuture.completedFuture(lazyTracks);
            });
  }


  private CompletableFuture<String> getTrackId(String input) {
    String id = SpotifyJson.extractId(input, "/track/");

    if (id == null || id.isBlank()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Could not read Spotify track ID."));
    }

    return CompletableFuture.completedFuture(id);
  }

  @SuppressWarnings("null")
  private CompletableFuture<SpotifyTrack> getTrack(String id) {
    CompletableFuture<String> tokenFuture =
        hasUserAuthorization() ? getUserToken() : getClientToken();

    return tokenFuture.thenCompose(
        token -> {
          String url = API_URL + "/tracks/" + SpotifyJson.enc(id) + "?market=" + SpotifyJson.enc(market);

          HttpRequest request =
              HttpRequest.newBuilder()
                  .uri(URI.create(url))
                  .timeout(Duration.ofSeconds(15))
                  .header("Authorization", "Bearer " + token)
                  .GET()
                  .build();

          return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
              .thenApply(
                  response -> {
                    if (response.statusCode() != 200) {
                      throw new IllegalStateException(
                          "Spotify track request returned HTTP " + response.statusCode());
                    }

                    String json = response.body();

                    com.google.gson.JsonObject root =
                        com.google.gson.JsonParser.parseString(json).getAsJsonObject();

                    String title =
                        root.has("name") && !root.get("name").isJsonNull()
                            ? root.get("name").getAsString()
                            : "Unknown Title";

                    long durationMs =
                        root.has("duration_ms") && !root.get("duration_ms").isJsonNull()
                            ? root.get("duration_ms").getAsLong()
                            : 0L;

                    String artist = "Unknown Artist";

                    if (root.has("artists") && root.get("artists").isJsonArray()) {
                      com.google.gson.JsonArray artists = root.getAsJsonArray("artists");

                      java.util.List<String> artistList = new java.util.ArrayList<>();

                      for (com.google.gson.JsonElement el : artists) {
                        if (el.isJsonObject()) {
                          com.google.gson.JsonObject a = el.getAsJsonObject();

                          if (a.has("name") && !a.get("name").isJsonNull()) {
                            artistList.add(a.get("name").getAsString());
                          }
                        }
                      }

                      if (!artistList.isEmpty()) {
                        artist = String.join(", ", artistList);
                      }
                    }

                    plugin
                        .getLogger()
                        .info(
                            "[VibesInDev] Resolved Spotify track: "
                                + artist
                                + " - "
                                + title
                                + " ("
                                + (durationMs / 1000)
                                + "s)");

                    return new SpotifyTrack(id, title, artist, durationMs / 1000);
                  });
        });
  }

  private CompletableFuture<List<SpotifyTrack>> getPlaylistItems(String playlistId) {
    CompletableFuture<String> tokenFuture =
        hasUserAuthorization() ? getUserToken() : getClientToken();

    return tokenFuture.thenCompose(
        token -> getPlaylistPage(playlistId, token, 0, new ArrayList<>()));
  }

  private CompletableFuture<List<SpotifyTrack>> getPlaylistPage(
      String playlistId, String token, int offset, List<SpotifyTrack> result) {
    String url =
        API_URL
            + "/playlists/"
            + SpotifyJson.enc(playlistId)
            + "/tracks?limit=50&offset="
            + offset
            + "&market="
            + SpotifyJson.enc(market);

    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build();

    return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        .thenCompose(
            response -> {
              if (response.statusCode() == 401) {
                plugin
                    .getLogger()
                    .warning(
                        "[VibesInDev] Spotify 401 — client token may be invalid. Check"
                            + " client-id/client-secret in config.yml. Body: "
                            + response.body());

                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Spotify authorization failed (401). Check your client-id and client-secret"
                            + " in config.yml."));
              }

              if (response.statusCode() == 403) {
                plugin.getLogger().warning("[VibesInDev] Spotify 403 for playlist " + playlistId);

                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Cannot access this playlist (403 Forbidden). Run /music spotify login."));
              }

              if (response.statusCode() == 404) {
                plugin
                    .getLogger()
                    .warning(
                        "[VibesInDev] Spotify playlist HTTP 404 for "
                            + playlistId
                            + " (userAuthorized="
                            + hasUserAuthorization()
                            + ")");

                if (!hasUserAuthorization()) {
                  return CompletableFuture.failedFuture(
                      new IllegalStateException(
                          "Spotify playlist not found or private. Run '/music spotify login' to"
                              + " access private/collaborative playlists, or make the playlist"
                              + " public in Spotify."));
                } else {
                  return CompletableFuture.failedFuture(
                      new IllegalStateException(
                          "Spotify playlist not found (404). Verify the link or check playlist"
                              + " permissions in Spotify."));
                }
              }

              if (response.statusCode() != 200) {
                plugin
                    .getLogger()
                    .warning(
                        "[VibesInDev] Spotify playlist HTTP "
                            + response.statusCode()
                            + " body: "
                            + response
                                .body()
                                .substring(0, Math.min(300, response.body().length())));

                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Spotify playlist request returned HTTP " + response.statusCode()));
              }

              String json = response.body();

              List<SpotifyTrack> page = SpotifyJson.parsePlaylistItems(json);

              result.addAll(page);

              int total = (int) SpotifyJson.numberLong(json, "total", result.size());

              if (result.size() >= total || page.isEmpty()) {
                return CompletableFuture.completedFuture(result);
              }

              return getPlaylistPage(playlistId, token, offset + page.size(), result);
            });
  }

  // =========================================================

  /** Unified Track parser from Spotify track JsonObject (fixes F15). */

  public CompletableFuture<List<String>> fetchUserTopArtists(UUID playerUuid, String timeRange) {
    return getUserToken(playerUuid)
        .thenCompose(
            token -> {
              if (token == null) {
                return CompletableFuture.completedFuture(Collections.<String>emptyList());
              }

              String url =
                  API_URL
                      + "/me/top/artists?time_range="
                      + SpotifyJson.enc(timeRange != null ? timeRange : "medium_term")
                      + "&limit=50";

              HttpRequest request =
                  HttpRequest.newBuilder()
                      .uri(URI.create(url))
                      .timeout(Duration.ofSeconds(15))
                      .header("Authorization", "Bearer " + token)
                      .GET()
                      .build();

              return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenApply(
                      response -> {
                        List<String> artists = new ArrayList<>();

                        if (response.statusCode() == 200) {
                          try {
                            com.google.gson.JsonObject root =
                                com.google.gson.JsonParser.parseString(response.body())
                                    .getAsJsonObject();

                            if (root.has("items") && root.get("items").isJsonArray()) {
                              for (com.google.gson.JsonElement el : root.getAsJsonArray("items")) {
                                if (el.isJsonObject()) {
                                  com.google.gson.JsonObject obj = el.getAsJsonObject();

                                  if (obj.has("name") && !obj.get("name").isJsonNull()) {
                                    artists.add(obj.get("name").getAsString());
                                  }
                                }
                              }
                            }
                          } catch (Exception ignored) {
                          }
                        }

                        return artists;
                      });
            });
  }

  /** Fetches micro-genres for an artist from GET /v1/artists/{id}. */
  public CompletableFuture<List<String>> fetchArtistGenres(String artistId) {
    return getClientToken()
        .thenCompose(
            token -> {
              String url = API_URL + "/artists/" + SpotifyJson.enc(artistId);

              HttpRequest request =
                  HttpRequest.newBuilder()
                      .uri(URI.create(url))
                      .timeout(Duration.ofSeconds(15))
                      .header("Authorization", "Bearer " + token)
                      .GET()
                      .build();

              return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenApply(
                      response -> {
                        List<String> genres = new ArrayList<>();

                        if (response.statusCode() == 200) {
                          try {
                            com.google.gson.JsonObject root =
                                com.google.gson.JsonParser.parseString(response.body())
                                    .getAsJsonObject();

                            if (root.has("genres") && root.get("genres").isJsonArray()) {
                              for (com.google.gson.JsonElement el : root.getAsJsonArray("genres")) {
                                genres.add(el.getAsString());
                              }
                            }
                          } catch (Exception ignored) {
                          }
                        }

                        return genres;
                      });
            });
  }

  public boolean isFeatureAvailable(SpotifyHttp.Feature feature) {
    return spotifyHttp == null || !spotifyHttp.isFeatureDisabled(feature);
  }

  public CompletableFuture<List<String>> searchArtistGenres(String artistName) {
    if (artistName == null
        || artistName.isBlank()
        || !isFeatureAvailable(SpotifyHttp.Feature.ARTIST_LOOKUP)) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    return getClientToken()
        .thenCompose(
            token -> {
              String url = API_URL + "/search?q=" + SpotifyJson.enc(artistName) + "&type=artist&limit=1";
              HttpRequest request =
                  HttpRequest.newBuilder()
                      .uri(URI.create(url))
                      .timeout(Duration.ofSeconds(10))
                      .header("Authorization", "Bearer " + token)
                      .GET()
                      .build();
              return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenApply(
                      res -> {
                        List<String> genres = new ArrayList<>();
                        if (res.statusCode() == 200 && res.body() != null) {
                          try {
                            com.google.gson.JsonObject root =
                                com.google.gson.JsonParser.parseString(res.body())
                                    .getAsJsonObject();
                            if (root.has("artists")
                                && root.getAsJsonObject("artists").has("items")) {
                              com.google.gson.JsonArray items =
                                  root.getAsJsonObject("artists").getAsJsonArray("items");
                              if (items.size() > 0) {
                                com.google.gson.JsonObject artistObj =
                                    items.get(0).getAsJsonObject();
                                if (artistObj.has("id") && !artistObj.get("id").isJsonNull()) {
                                  String foundId = artistObj.get("id").getAsString();
                                  registerKnownArtist(artistName, foundId);
                                  if (artistObj.has("name")
                                      && !artistObj.get("name").isJsonNull()) {
                                    registerKnownArtist(
                                        artistObj.get("name").getAsString(), foundId);
                                  }
                                }
                                if (artistObj.has("genres")) {
                                  for (com.google.gson.JsonElement el :
                                      artistObj.getAsJsonArray("genres")) {
                                    genres.add(el.getAsString());
                                  }
                                }
                              }
                            }
                          } catch (Exception e) {
                            plugin
                                .getLogger()
                                .warning(
                                    "[VibesInDev] Failed to parse artist genres search: "
                                        + e.getMessage());
                          }
                        } else if (res.statusCode() == 404
                            || res.statusCode() == 403
                            || res.statusCode() == 410) {
                          spotifyHttp.disableFeature(SpotifyHttp.Feature.ARTIST_LOOKUP);
                        }
                        return genres;
                      })
                  .exceptionally(ex -> Collections.emptyList());
            });
  }

  /** Fetches artist top tracks from GET /v1/artists/{id}/top-tracks. */
  public CompletableFuture<List<Track>> getArtistTopTracks(String artistId) {
    if (artistId == null
        || artistId.isBlank()
        || !isFeatureAvailable(SpotifyHttp.Feature.ARTIST_TOP_TRACKS)) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }

    return getClientToken()
        .thenCompose(
            token -> {
              String url =
                  API_URL + "/artists/" + SpotifyJson.enc(artistId) + "/top-tracks?market=" + SpotifyJson.enc(market);
              HttpRequest request =
                  HttpRequest.newBuilder()
                      .uri(URI.create(url))
                      .timeout(Duration.ofSeconds(10))
                      .header("Authorization", "Bearer " + token)
                      .GET()
                      .build();

              return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenApply(
                      response -> {
                        List<Track> tracks = new ArrayList<>();
                        if (response.statusCode() == 200 && response.body() != null) {
                          try {
                            com.google.gson.JsonObject root =
                                com.google.gson.JsonParser.parseString(response.body())
                                    .getAsJsonObject();
                            if (root.has("tracks") && root.get("tracks").isJsonArray()) {
                              for (com.google.gson.JsonElement el : root.getAsJsonArray("tracks")) {
                                if (el.isJsonObject()) {
                                  dev.redbeastsam.vibesindev.model.Track parsed =
                                      parseTrack(el.getAsJsonObject());
                                  if (parsed != null) {
                                    tracks.add(parsed);
                                  }
                                }
                              }
                            }
                          } catch (Exception e) {
                            if (plugin != null && plugin.getLogger() != null) {
                              plugin
                                  .getLogger()
                                  .warning(
                                      "[VibesInDev] Failed to parse artist top tracks: "
                                          + e.getMessage());
                            }
                          }
                        } else if (response.statusCode() == 404
                            || response.statusCode() == 403
                            || response.statusCode() == 410) {
                          spotifyHttp.disableFeature(SpotifyHttp.Feature.ARTIST_TOP_TRACKS);
                        }
                        return tracks;
                      })
                  .exceptionally(ex -> Collections.emptyList());
            });
  }

  /** Searches for tracks in Spotify by micro-genre: GET /v1/search?q=genre:"{genre}"&type=track. */
  public CompletableFuture<List<Track>> searchGenreTracks(String genre, int limit) {
    if (genre == null || genre.isBlank() || !isFeatureAvailable(SpotifyHttp.Feature.GENRE_SEARCH)) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }

    return getClientToken()
        .thenCompose(token -> executeGenreSearch(genre, Math.min(50, limit), token, true));
  }

  private CompletableFuture<List<Track>> executeGenreSearch(
      String genre, int limit, String token, boolean allowRetryOn400) {
    String url =
        API_URL
            + "/search?q=genre:"
            + SpotifyJson.enc("\"" + genre + "\"")
            + "&type=track&limit="
            + limit
            + "&market="
            + SpotifyJson.enc(market);
    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build();

    return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        .thenCompose(
            response -> {
              int status = response.statusCode();
              if (status == 200 && response.body() != null) {
                List<Track> tracks = new ArrayList<>();
                try {
                  com.google.gson.JsonObject root =
                      com.google.gson.JsonParser.parseString(response.body()).getAsJsonObject();
                  if (root.has("tracks") && root.getAsJsonObject("tracks").has("items")) {
                    for (com.google.gson.JsonElement el :
                        root.getAsJsonObject("tracks").getAsJsonArray("items")) {
                      if (el.isJsonObject()) {
                        Track parsed = parseTrack(el.getAsJsonObject());
                        if (parsed != null) {
                          tracks.add(parsed);
                        }
                      }
                    }
                  }
                } catch (Exception e) {
                  plugin
                      .getLogger()
                      .warning(
                          "[VibesInDev] Failed to parse genre search tracks: " + e.getMessage());
                }
                return CompletableFuture.completedFuture(tracks);
              } else if (status == 400 && allowRetryOn400 && limit > 4) {
                // Handle 400 on limit gracefully by retrying once with smaller limit
                return executeGenreSearch(genre, Math.max(1, limit / 2), token, false);
              } else if (status == 403 || status == 404 || status == 410) {
                spotifyHttp.disableFeature(SpotifyHttp.Feature.GENRE_SEARCH);
              }
              return CompletableFuture.completedFuture(Collections.emptyList());
            })
        .exceptionally(ex -> Collections.emptyList());
  }

  /**
   * Ingests real Spotify taste profile data for a player and feeds it to the RecommendationManager.
   */
  public CompletableFuture<List<SpotifyArtistSummary>> fetchUserTopArtistSummaries(
      UUID playerUuid, String timeRange) {
    return getUserToken(playerUuid)
        .thenCompose(
            token -> {
              String url =
                  API_URL
                      + "/me/top/artists?time_range="
                      + SpotifyJson.enc(timeRange != null ? timeRange : "medium_term")
                      + "&limit=50";
              HttpRequest request =
                  HttpRequest.newBuilder()
                      .uri(URI.create(url))
                      .timeout(Duration.ofSeconds(15))
                      .header("Authorization", "Bearer " + token)
                      .GET()
                      .build();

              return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenApply(
                      response -> {
                        List<SpotifyArtistSummary> list = new ArrayList<>();
                        if (response.statusCode() == 200) {
                          try {
                            com.google.gson.JsonObject root =
                                com.google.gson.JsonParser.parseString(response.body())
                                    .getAsJsonObject();
                            if (root.has("items") && root.get("items").isJsonArray()) {
                              for (com.google.gson.JsonElement el : root.getAsJsonArray("items")) {
                                if (el.isJsonObject()) {
                                  com.google.gson.JsonObject obj = el.getAsJsonObject();
                                  String id =
                                      obj.has("id") && !obj.get("id").isJsonNull()
                                          ? obj.get("id").getAsString()
                                          : "";
                                  String name =
                                      obj.has("name") && !obj.get("name").isJsonNull()
                                          ? obj.get("name").getAsString()
                                          : "";
                                  List<String> genres = new ArrayList<>();
                                  if (obj.has("genres") && obj.get("genres").isJsonArray()) {
                                    for (com.google.gson.JsonElement g :
                                        obj.getAsJsonArray("genres")) {
                                      if (!g.isJsonNull()) genres.add(g.getAsString());
                                    }
                                  }
                                  if (!name.isBlank()) {
                                    list.add(new SpotifyArtistSummary(id, name, genres));
                                    if (!id.isBlank()) {
                                      registerKnownArtist(name, id);
                                    }
                                  }
                                }
                              }
                            }
                          } catch (Exception ignored) {
                          }
                        }
                        return list;
                      });
            });
  }

  public CompletableFuture<List<SpotifyArtistSummary>> fetchRelatedArtists(
      UUID playerUuid, String artistId) {
    if (artistId == null || artistId.isBlank()) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    return (hasUserAuthorization(playerUuid) ? getUserToken(playerUuid) : getClientToken())
        .thenCompose(
            token -> {
              String url = API_URL + "/artists/" + SpotifyJson.enc(artistId) + "/related-artists";
              HttpRequest request =
                  HttpRequest.newBuilder()
                      .uri(URI.create(url))
                      .timeout(Duration.ofSeconds(10))
                      .header("Authorization", "Bearer " + token)
                      .GET()
                      .build();

              return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenApply(
                      response -> {
                        List<SpotifyArtistSummary> list = new ArrayList<>();
                        if (response.statusCode() == 200) {
                          try {
                            com.google.gson.JsonObject root =
                                com.google.gson.JsonParser.parseString(response.body())
                                    .getAsJsonObject();
                            if (root.has("artists") && root.get("artists").isJsonArray()) {
                              for (com.google.gson.JsonElement el :
                                  root.getAsJsonArray("artists")) {
                                if (el.isJsonObject()) {
                                  com.google.gson.JsonObject obj = el.getAsJsonObject();
                                  String id =
                                      obj.has("id") && !obj.get("id").isJsonNull()
                                          ? obj.get("id").getAsString()
                                          : "";
                                  String name =
                                      obj.has("name") && !obj.get("name").isJsonNull()
                                          ? obj.get("name").getAsString()
                                          : "";
                                  List<String> genres = new ArrayList<>();
                                  if (obj.has("genres") && obj.get("genres").isJsonArray()) {
                                    for (com.google.gson.JsonElement g :
                                        obj.getAsJsonArray("genres")) {
                                      if (!g.isJsonNull()) genres.add(g.getAsString());
                                    }
                                  }
                                  if (!name.isBlank()) {
                                    list.add(new SpotifyArtistSummary(id, name, genres));
                                  }
                                }
                              }
                            }
                          } catch (Exception ignored) {
                          }
                        }
                        return list;
                      })
                  .exceptionally(err -> Collections.emptyList());
            });
  }

  public CompletableFuture<Void> syncTasteProfile(Player player) {
    if (player == null) return CompletableFuture.completedFuture(null);
    UUID uuid = player.getUniqueId();
    if (!hasUserAuthorization(uuid)) {
      return CompletableFuture.completedFuture(null);
    }

    plugin
        .getLogger()
        .info("[VibesInDev] Synchronizing Spotify taste profile for " + player.getName() + "...");

    CompletableFuture<List<SpotifyArtistSummary>> shortTerm =
        fetchUserTopArtistSummaries(uuid, "short_term");
    CompletableFuture<List<SpotifyArtistSummary>> mediumTerm =
        fetchUserTopArtistSummaries(uuid, "medium_term");

    return CompletableFuture.allOf(shortTerm, mediumTerm)
        .thenRun(
            () -> {
              try {
                List<SpotifyArtistSummary> st = shortTerm.getNow(Collections.emptyList());
                List<SpotifyArtistSummary> mt = mediumTerm.getNow(Collections.emptyList());

                List<String> stNames = new ArrayList<>();
                for (SpotifyArtistSummary a : st) stNames.add(a.name());

                List<String> mtNames = new ArrayList<>();
                for (SpotifyArtistSummary a : mt) mtNames.add(a.name());

                if (plugin.recommendations() != null) {
                  PlayerTasteProfile profile = plugin.recommendations().getOrCreateProfile(uuid);
                  profile.ingestSpotifyArtists(stNames, mtNames);

                  // Ingest real Spotify micro-genres from top artists (idempotent, rank-weighted)
                  profile.clearSpotifyGenreMass();
                  int rank = 1;
                  int stTotal = Math.max(1, st.size());
                  for (SpotifyArtistSummary a : st) {
                    double weight =
                        1.0 * (1.0 - ((double) (rank - 1) / stTotal) * 0.5); // 1.0 down to 0.5
                    profile.ingestSpotifyArtistGenres(a.genres(), weight);
                    rank++;
                  }
                  rank = 1;
                  int mtTotal = Math.max(1, mt.size());
                  for (SpotifyArtistSummary a : mt) {
                    double weight =
                        0.7 * (1.0 - ((double) (rank - 1) / mtTotal) * 0.5); // 0.7 down to 0.35
                    profile.ingestSpotifyArtistGenres(a.genres(), weight);
                    rank++;
                  }

                  // Related artists dynamic expansion removed (fixes F17: deprecated 404 endpoint &
                  // stops genre pollution)

                  if (plugin.recommendations() != null) {
                    plugin.recommendations().saveProfile(uuid);
                    if (plugin.recommendations().genreResolver() != null) {
                      plugin.recommendations().genreResolver().warmTopArtists(profile, 50);
                    }
                  }

                  plugin
                      .getLogger()
                      .info(
                          "[VibesInDev] Ingested "
                              + (st.size() + mt.size())
                              + " Spotify top artists and expanded related artist lineage for "
                              + player.getName()
                              + ".");
                  player.sendMessage(
                      ChatColor.GREEN
                          + "✔ "
                          + ChatColor.WHITE
                          + "Spotify taste profile synchronized ("
                          + st.size()
                          + " recent favorite artists + band/solo lineage).");
                }

                // Also sync familiar tracks (top tracks, saved tracks, recently played)
                syncFamiliarTracks(uuid);
              } catch (Exception e) {
                plugin
                    .getLogger()
                    .warning(
                        "[VibesInDev] Failed to ingest Spotify taste profile: " + e.getMessage());
              }
            });
  }

  public CompletableFuture<List<Track>> fetchUserTopTracks(
      UUID playerUuid, String timeRange, int limit) {
    if (!isFeatureAvailable(SpotifyHttp.Feature.USER_TOP_TRACKS)) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    return getUserToken(playerUuid)
        .thenCompose(
            token -> {
              if (token == null || token.isBlank()) {
                return CompletableFuture.completedFuture(Collections.emptyList());
              }
              int lim = Math.max(1, Math.min(limit, 50));
              String url =
                  API_URL
                      + "/me/top/tracks?time_range="
                      + SpotifyJson.enc(timeRange != null ? timeRange : "medium_term")
                      + "&limit="
                      + lim;
              HttpRequest request =
                  HttpRequest.newBuilder()
                      .uri(URI.create(url))
                      .timeout(Duration.ofSeconds(10))
                      .header("Authorization", "Bearer " + token)
                      .GET()
                      .build();

              return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenApply(
                      res -> {
                        List<Track> list = new ArrayList<>();
                        if (res.statusCode() == 200 && res.body() != null) {
                          try {
                            com.google.gson.JsonObject root =
                                com.google.gson.JsonParser.parseString(res.body())
                                    .getAsJsonObject();
                            if (root.has("items") && root.get("items").isJsonArray()) {
                              for (com.google.gson.JsonElement el : root.getAsJsonArray("items")) {
                                if (el.isJsonObject()) {
                                  Track t = parseTrack(el.getAsJsonObject());
                                  if (t != null) list.add(t);
                                }
                              }
                            }
                          } catch (Exception e) {
                            if (plugin != null && plugin.getLogger() != null) {
                              plugin
                                  .getLogger()
                                  .warning(
                                      "[VibesInDev] Failed to parse user top tracks: "
                                          + e.getMessage());
                            }
                          }
                        } else if (res.statusCode() == 403
                            || res.statusCode() == 404
                            || res.statusCode() == 410) {
                          spotifyHttp.disableFeature(SpotifyHttp.Feature.USER_TOP_TRACKS);
                        }
                        return list;
                      })
                  .exceptionally(ex -> Collections.emptyList());
            });
  }

  public CompletableFuture<List<Track>> fetchUserSavedTracks(UUID playerUuid, int limit) {
    if (!isFeatureAvailable(SpotifyHttp.Feature.USER_SAVED_TRACKS)) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    return getUserToken(playerUuid)
        .thenCompose(
            token -> {
              if (token == null || token.isBlank()) {
                return CompletableFuture.completedFuture(Collections.emptyList());
              }
              int lim = Math.max(1, Math.min(limit, 50));
              String url = API_URL + "/me/tracks?limit=" + lim;
              HttpRequest request =
                  HttpRequest.newBuilder()
                      .uri(URI.create(url))
                      .timeout(Duration.ofSeconds(10))
                      .header("Authorization", "Bearer " + token)
                      .GET()
                      .build();

              return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenApply(
                      res -> {
                        List<Track> list = new ArrayList<>();
                        if (res.statusCode() == 200 && res.body() != null) {
                          try {
                            com.google.gson.JsonObject root =
                                com.google.gson.JsonParser.parseString(res.body())
                                    .getAsJsonObject();
                            if (root.has("items") && root.get("items").isJsonArray()) {
                              for (com.google.gson.JsonElement el : root.getAsJsonArray("items")) {
                                if (el.isJsonObject()) {
                                  com.google.gson.JsonObject item = el.getAsJsonObject();
                                  if (item.has("track") && item.get("track").isJsonObject()) {
                                    Track t = parseTrack(item.getAsJsonObject("track"));
                                    if (t != null) list.add(t);
                                  }
                                }
                              }
                            }
                          } catch (Exception e) {
                            if (plugin != null && plugin.getLogger() != null) {
                              plugin
                                  .getLogger()
                                  .warning(
                                      "[VibesInDev] Failed to parse user saved tracks: "
                                          + e.getMessage());
                            }
                          }
                        } else if (res.statusCode() == 403
                            || res.statusCode() == 404
                            || res.statusCode() == 410) {
                          spotifyHttp.disableFeature(SpotifyHttp.Feature.USER_SAVED_TRACKS);
                        }
                        return list;
                      })
                  .exceptionally(ex -> Collections.emptyList());
            });
  }

  public CompletableFuture<List<Track>> fetchUserRecentlyPlayed(UUID playerUuid, int limit) {
    if (!isFeatureAvailable(SpotifyHttp.Feature.USER_RECENTLY_PLAYED)) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    return getUserToken(playerUuid)
        .thenCompose(
            token -> {
              if (token == null || token.isBlank()) {
                return CompletableFuture.completedFuture(Collections.emptyList());
              }
              int lim = Math.max(1, Math.min(limit, 50));
              String url = API_URL + "/me/player/recently-played?limit=" + lim;
              HttpRequest request =
                  HttpRequest.newBuilder()
                      .uri(URI.create(url))
                      .timeout(Duration.ofSeconds(10))
                      .header("Authorization", "Bearer " + token)
                      .GET()
                      .build();

              return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                  .thenApply(
                      res -> {
                        List<Track> list = new ArrayList<>();
                        if (res.statusCode() == 200 && res.body() != null) {
                          try {
                            com.google.gson.JsonObject root =
                                com.google.gson.JsonParser.parseString(res.body())
                                    .getAsJsonObject();
                            if (root.has("items") && root.get("items").isJsonArray()) {
                              for (com.google.gson.JsonElement el : root.getAsJsonArray("items")) {
                                if (el.isJsonObject()) {
                                  com.google.gson.JsonObject item = el.getAsJsonObject();
                                  if (item.has("track") && item.get("track").isJsonObject()) {
                                    Track t = parseTrack(item.getAsJsonObject("track"));
                                    if (t != null) list.add(t);
                                  }
                                }
                              }
                            }
                          } catch (Exception e) {
                            if (plugin != null && plugin.getLogger() != null) {
                              plugin
                                  .getLogger()
                                  .warning(
                                      "[VibesInDev] Failed to parse user recently played: "
                                          + e.getMessage());
                            }
                          }
                        } else if (res.statusCode() == 403
                            || res.statusCode() == 404
                            || res.statusCode() == 410) {
                          spotifyHttp.disableFeature(SpotifyHttp.Feature.USER_RECENTLY_PLAYED);
                        }
                        return list;
                      })
                  .exceptionally(ex -> Collections.emptyList());
            });
  }

  public CompletableFuture<Void> syncFamiliarTracks(UUID playerUuid) {
    if (playerUuid == null || plugin.cache() == null) {
      return CompletableFuture.completedFuture(null);
    }

    CompletableFuture<List<Track>> stTop = fetchUserTopTracks(playerUuid, "short_term", 50);
    CompletableFuture<List<Track>> mtTop = fetchUserTopTracks(playerUuid, "medium_term", 50);
    CompletableFuture<List<Track>> saved = fetchUserSavedTracks(playerUuid, 50);
    CompletableFuture<List<Track>> recent = fetchUserRecentlyPlayed(playerUuid, 50);

    return CompletableFuture.allOf(stTop, mtTop, saved, recent)
        .thenRun(
            () -> {
              try {
                List<Track> st = stTop.getNow(Collections.emptyList());
                List<Track> mt = mtTop.getNow(Collections.emptyList());
                List<Track> sv = saved.getNow(Collections.emptyList());
                List<Track> rc = recent.getNow(Collections.emptyList());

                if (!st.isEmpty())
                  plugin.cache().savePlayerSpotifyTracks(playerUuid, "top_short", st);
                if (!mt.isEmpty())
                  plugin.cache().savePlayerSpotifyTracks(playerUuid, "top_medium", mt);
                if (!sv.isEmpty()) plugin.cache().savePlayerSpotifyTracks(playerUuid, "saved", sv);
                if (!rc.isEmpty()) plugin.cache().savePlayerSpotifyTracks(playerUuid, "recent", rc);
              } catch (Exception e) {
                if (plugin != null && plugin.getLogger() != null) {
                  plugin
                      .getLogger()
                      .warning(
                          "[VibesInDev] Failed to save familiar Spotify tracks: " + e.getMessage());
                }
              }
            });
  }


  private CompletableFuture<List<SpotifyTrack>> getAlbumItems(String albumId) {
    CompletableFuture<String> tokenFuture =
        hasUserAuthorization() ? getUserToken() : getClientToken();

    return tokenFuture.thenCompose(token -> getAlbumPage(albumId, token, 0, new ArrayList<>()));
  }

  private CompletableFuture<List<SpotifyTrack>> getAlbumPage(
      String albumId, String token, int offset, List<SpotifyTrack> result) {
    String url =
        API_URL
            + "/albums/"
            + SpotifyJson.enc(albumId)
            + "/tracks?limit=50&offset="
            + offset
            + "&market="
            + SpotifyJson.enc(market);

    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build();

    return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        .thenCompose(
            response -> {
              if (response.statusCode() != 200) {
                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Spotify album request returned HTTP " + response.statusCode()));
              }

              String json = response.body();

              List<SpotifyTrack> page = SpotifyJson.parseAlbumItems(json);

              result.addAll(page);

              int total = (int) SpotifyJson.numberLong(json, "total", result.size());

              if (result.size() >= total || page.isEmpty()) {
                return CompletableFuture.completedFuture(result);
              }

              return getAlbumPage(albumId, token, offset + page.size(), result);
            });
  }


}
