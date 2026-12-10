package dev.redbeastsam.vibesindev.spotify;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.audio.YtDlpManager;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.recommendation.ArtistNames;
import dev.redbeastsam.vibesindev.recommendation.PlayerTasteProfile;
import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import org.bukkit.ChatColor;
import org.bukkit.Server;
import org.bukkit.entity.Player;

public final class SpotifyClient {
  public record UserSession(String accessToken, String refreshToken, long expiresAt) {}

  public record PendingState(UUID playerUuid, long expiresAt) {}

  public record SpotifyArtistSummary(String id, String name, List<String> genres) {}

  private static final String DEFAULT_API_URL = "https://api.spotify.com/v1";
  private static final int MAX_KNOWN_ARTIST_IDS = 5000;
  private static final Map<String, String> KNOWN_ARTIST_IDS = new ConcurrentHashMap<>();

  public static void registerKnownArtist(String artistName, String artistId) {
    if (artistName != null && artistId != null && !artistName.isBlank() && !artistId.isBlank()) {
      String normalized = ArtistNames.normalize(artistName);
      if (!KNOWN_ARTIST_IDS.containsKey(normalized)
          && KNOWN_ARTIST_IDS.size() >= MAX_KNOWN_ARTIST_IDS) {
        KNOWN_ARTIST_IDS.clear();
      }
      KNOWN_ARTIST_IDS.put(normalized, artistId);
    }
  }

  public String getKnownArtistId(String artistName) {
    if (artistName == null || artistName.isBlank()) return null;
    return KNOWN_ARTIST_IDS.get(ArtistNames.normalize(artistName));
  }

  public static void clearKnownArtistIds() {
    KNOWN_ARTIST_IDS.clear();
  }

  private final VibesInDevPlugin plugin;
  private final HttpClient http;
  private final SpotifyHttp spotifyHttp;
  private final String apiUrl;
  private final String market;
  private final SpotifyTokenStore tokenStore;
  private final SpotifyAuthServer authServer;

  public SpotifyClient(VibesInDevPlugin plugin, YtDlpManager ytDlp) {
    this(
        plugin,
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build(),
        DEFAULT_API_URL,
        null,
        new File(plugin.getDataFolder(), "spotify_users"),
        plugin.getConfig().getString("spotify.client-id", ""),
        plugin.getConfig().getString("spotify.client-secret", ""),
        plugin.getConfig().getString("spotify.redirect-uri", "http://127.0.0.1:8888/callback"),
        plugin.getConfig().getString("spotify.market", "IN"));
    File usersDir = new File(plugin.getDataFolder(), "spotify_users");
    if (!usersDir.exists()) {
      usersDir.mkdirs();
    }
    this.tokenStore.loadAllUserSessions();
  }

  SpotifyClient(
      VibesInDevPlugin plugin,
      HttpClient http,
      String apiUrl,
      String accountsUrl,
      File usersDir,
      String clientId,
      String clientSecret,
      String redirectUri,
      String market) {
    this.plugin = plugin;
    this.http = http;
    this.spotifyHttp = new SpotifyHttp();
    this.apiUrl = apiUrl != null ? apiUrl : DEFAULT_API_URL;
    this.market = market != null ? market : "US";
    this.tokenStore =
        new SpotifyTokenStore(plugin, http, usersDir, clientId, clientSecret, accountsUrl);
    this.authServer =
        new SpotifyAuthServer(
            plugin,
            http,
            tokenStore,
            clientId,
            clientSecret,
            redirectUri,
            this::syncTasteProfile,
            accountsUrl);
  }

  SpotifyHttp getSpotifyHttp() {
    return spotifyHttp;
  }

  SpotifyTokenStore getTokenStore() {
    return tokenStore;
  }

  public boolean isConfigured() {
    return tokenStore.isConfigured();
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

  public String beginLogin(Player player) {
    return authServer.beginLogin(player);
  }

  public CompletableFuture<String> exchangeCodeForPlayer(Player player, String rawCodeInput) {
    return authServer.exchangeCodeForPlayer(player, rawCodeInput);
  }

  public CompletableFuture<String> getUserToken(UUID playerUuid) {
    return tokenStore.getUserToken(playerUuid);
  }

  private CompletableFuture<String> getClientToken() {
    return tokenStore.getClientToken();
  }

  private static HttpRequest buildGetRequest(String url, String token, int timeoutSeconds) {
    return HttpRequest.newBuilder()
        .uri(URI.create(url))
        .timeout(Duration.ofSeconds(timeoutSeconds))
        .header("Authorization", "Bearer " + token)
        .GET()
        .build();
  }

  private CompletableFuture<HttpResponse<String>> getJson(
      CompletableFuture<String> tokenFuture,
      String url,
      int timeoutSeconds,
      SpotifyHttp.Feature feature,
      Supplier<CompletableFuture<String>> tokenRefresher) {
    return tokenFuture.thenCompose(
        token -> {
          if (token == null || token.isBlank()) {
            return CompletableFuture.failedFuture(
                new IllegalStateException("Spotify token is unavailable."));
          }
          Function<String, HttpRequest> req = t -> buildGetRequest(url, t, timeoutSeconds);
          return spotifyHttp.executeWithRetryLazy(
              http, req.apply(token), feature, req, tokenRefresher);
        });
  }

  private <T> CompletableFuture<List<T>> fetchList(
      SpotifyHttp.Feature feature,
      Supplier<CompletableFuture<String>> tokenSupplier,
      Supplier<CompletableFuture<String>> tokenRefresher,
      String url,
      int timeoutSeconds,
      Function<String, List<T>> parser) {
    if (!isFeatureAvailable(feature)) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    return getJson(tokenSupplier.get(), url, timeoutSeconds, feature, tokenRefresher)
        .thenApply(
            res ->
                res.statusCode() == 200 && res.body() != null
                    ? parser.apply(res.body())
                    : Collections.<T>emptyList())
        .exceptionally(ex -> Collections.emptyList());
  }

  private JsonObject parseJsonLogged(String json, String context) {
    if (json == null || json.isBlank()) return null;
    try {
      return JsonParser.parseString(json).getAsJsonObject();
    } catch (Exception e) {
      if (plugin != null && plugin.getLogger() != null) {
        plugin
            .getLogger()
            .warning("[VibesInDev] Failed to parse " + context + ": " + e.getMessage());
      }
      return null;
    }
  }

  private List<Track> parseTrackListLogged(
      String json, String arrayKey, boolean wrapped, String context) {
    JsonObject root = parseJsonLogged(json, context);
    return SpotifyJson.parseTrackList(SpotifyJson.objArray(root, arrayKey), wrapped);
  }

  private static Track toLazyTrack(String id, String title, String artist, long durationSeconds) {
    return new Track(
        id,
        title,
        artist,
        durationSeconds,
        "spotify-lazy:" + artist + " - " + title + "::" + durationSeconds);
  }

  private List<Track> toLazyTracks(List<SpotifyTrack> items) {
    if (items == null || items.isEmpty()) {
      return List.of();
    }
    int maxTracks =
        Math.max(
            1,
            plugin != null && plugin.getConfig() != null
                ? plugin.getConfig().getInt("spotify.playlists.max-tracks", 500)
                : 500);
    int limit = Math.min(items.size(), maxTracks);
    List<Track> lazyTracks = new ArrayList<>(limit);
    for (int i = 0; i < limit; i++) {
      SpotifyTrack item = items.get(i);
      lazyTracks.add(toLazyTrack(item.id(), item.title(), item.artist(), item.durationSeconds()));
    }
    return lazyTracks;
  }

  public void shutdown() {
    authServer.shutdown();
  }

  public CompletableFuture<Track> resolveTrack(String input) {
    String id = SpotifyJson.extractId(input, "/track/");
    if (id == null || id.isBlank()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Could not read Spotify track ID."));
    }
    return getTrack(id)
        .thenApply(t -> toLazyTrack(t.id(), t.title(), t.artist(), t.durationSeconds()));
  }

  public CompletableFuture<List<Track>> resolvePlaylist(String input) {
    return resolveCollection(
        input,
        "/playlist/",
        "playlist",
        id ->
            paginateItems(
                apiUrl + "/playlists/" + SpotifyJson.enc(id) + "/tracks?limit=50&offset=",
                0,
                new ArrayList<>(),
                SpotifyJson::parsePlaylistItems,
                res -> playlistError(id, res)));
  }

  public CompletableFuture<List<Track>> resolveAlbum(String input) {
    return resolveCollection(
        input,
        "/album/",
        "album",
        id ->
            paginateItems(
                apiUrl + "/albums/" + SpotifyJson.enc(id) + "/tracks?limit=50&offset=",
                0,
                new ArrayList<>(),
                SpotifyJson::parseAlbumItems,
                res ->
                    new IllegalStateException(
                        "Spotify album request returned HTTP " + res.statusCode())));
  }

  private CompletableFuture<List<Track>> resolveCollection(
      String input,
      String marker,
      String kind,
      Function<String, CompletableFuture<List<SpotifyTrack>>> fetcher) {
    if (!isConfigured()) {
      return CompletableFuture.failedFuture(
          new IllegalStateException(
              "Spotify is not configured. Add client-id and client-secret to config.yml."));
    }
    String id = SpotifyJson.extractId(input, marker);
    if (id == null || id.isBlank()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Could not read Spotify " + kind + " ID."));
    }
    return fetcher.apply(id).thenApply(this::toLazyTracks);
  }

  @SuppressWarnings("null")
  private CompletableFuture<SpotifyTrack> getTrack(String id) {
    String url = apiUrl + "/tracks/" + SpotifyJson.enc(id) + "?market=" + SpotifyJson.enc(market);
    return getJson(getClientToken(), url, 15, null, tokenStore::forceRefreshClientToken)
        .thenApply(
            response -> {
              if (response.statusCode() != 200) {
                throw new IllegalStateException(
                    "Spotify track request returned HTTP " + response.statusCode());
              }
              JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
              String title = SpotifyJson.strOr(root, "name", "Unknown Title");
              long durationSec = SpotifyJson.numLong(root, "duration_ms", 0L) / 1000L;
              String artist = SpotifyJson.extractArtists(root, false, "Unknown Artist");
              if (plugin != null && plugin.getLogger() != null) {
                plugin
                    .getLogger()
                    .info(
                        "[VibesInDev] Resolved Spotify track: "
                            + artist
                            + " - "
                            + title
                            + " ("
                            + durationSec
                            + "s)");
              }
              return new SpotifyTrack(id, title, artist, durationSec);
            });
  }

  private RuntimeException playlistError(String playlistId, HttpResponse<String> response) {
    int status = response.statusCode();
    if (status == 401) {
      if (plugin != null && plugin.getLogger() != null) {
        plugin
            .getLogger()
            .warning(
                "[VibesInDev] Spotify 401 — client token may be invalid. Check"
                    + " client-id/client-secret in config.yml. Body: "
                    + response.body());
      }
      return new IllegalStateException(
          "Spotify authorization failed (401). Check your client-id and client-secret in"
              + " config.yml.");
    }
    if (status == 403) {
      if (plugin != null && plugin.getLogger() != null) {
        plugin.getLogger().warning("[VibesInDev] Spotify 403 for playlist " + playlistId);
      }
      return new IllegalStateException(
          "Cannot access this playlist (403 Forbidden). Make the playlist public in Spotify.");
    }
    if (status == 404) {
      if (plugin != null && plugin.getLogger() != null) {
        plugin.getLogger().warning("[VibesInDev] Spotify playlist HTTP 404 for " + playlistId);
      }
      return new IllegalStateException(
          "Spotify playlist not found or private. Make the playlist public in Spotify.");
    }
    if (plugin != null && plugin.getLogger() != null) {
      plugin
          .getLogger()
          .warning(
              "[VibesInDev] Spotify playlist HTTP "
                  + status
                  + " body: "
                  + response.body().substring(0, Math.min(300, response.body().length())));
    }
    return new IllegalStateException("Spotify playlist request returned HTTP " + status);
  }

  private CompletableFuture<List<SpotifyTrack>> paginateItems(
      String urlPrefix,
      int offset,
      List<SpotifyTrack> result,
      Function<String, List<SpotifyTrack>> pageParser,
      Function<HttpResponse<String>, RuntimeException> errorMapper) {
    String url = urlPrefix + offset + "&market=" + SpotifyJson.enc(market);
    return getJson(getClientToken(), url, 15, null, tokenStore::forceRefreshClientToken)
        .thenCompose(
            response -> {
              if (response.statusCode() != 200) {
                return CompletableFuture.failedFuture(errorMapper.apply(response));
              }
              String json = response.body();
              result.addAll(pageParser.apply(json));
              SpotifyJson.PageMeta meta = SpotifyJson.parsePageMeta(json, 50);
              int nextOffset = offset + meta.limit();
              if (meta.rawItemsCount() == 0
                  || meta.hasExplicitNextNull()
                  || offset + meta.rawItemsCount() >= meta.total()
                  || nextOffset <= offset) {
                return CompletableFuture.completedFuture(result);
              }
              return paginateItems(urlPrefix, nextOffset, result, pageParser, errorMapper);
            });
  }

  public boolean isFeatureAvailable(SpotifyHttp.Feature feature) {
    return spotifyHttp == null || !spotifyHttp.isFeatureDisabled(feature);
  }

  public CompletableFuture<List<String>> searchArtistGenres(String artistName) {
    if (artistName == null || artistName.isBlank()) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    String url = apiUrl + "/search?q=" + SpotifyJson.enc(artistName) + "&type=artist&limit=1";
    return fetchList(
        SpotifyHttp.Feature.ARTIST_LOOKUP,
        this::getClientToken,
        tokenStore::forceRefreshClientToken,
        url,
        10,
        body -> {
          List<String> genres = new ArrayList<>();
          JsonObject root = parseJsonLogged(body, "artist genres search");
          JsonArray items = SpotifyJson.objArray(SpotifyJson.objChild(root, "artists"), "items");
          if (items != null && !items.isEmpty() && items.get(0).isJsonObject()) {
            JsonObject artistObj = items.get(0).getAsJsonObject();
            String foundId = SpotifyJson.str(artistObj, "id");
            if (foundId != null) {
              registerKnownArtist(artistName, foundId);
              String foundName = SpotifyJson.str(artistObj, "name");
              if (foundName != null) {
                registerKnownArtist(foundName, foundId);
              }
            }
            JsonArray genreArr = SpotifyJson.objArray(artistObj, "genres");
            if (genreArr != null) {
              for (JsonElement el : genreArr) {
                if (el != null && !el.isJsonNull()) genres.add(el.getAsString());
              }
            }
          }
          return genres;
        });
  }

  /** Fetches artist top tracks from GET /v1/artists/{id}/top-tracks. */
  public CompletableFuture<List<Track>> getArtistTopTracks(String artistId) {
    if (artistId == null || artistId.isBlank()) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    String url =
        apiUrl + "/artists/" + SpotifyJson.enc(artistId) + "/top-tracks?market=" + SpotifyJson.enc(market);
    return fetchList(
        SpotifyHttp.Feature.ARTIST_TOP_TRACKS,
        this::getClientToken,
        tokenStore::forceRefreshClientToken,
        url,
        10,
        body -> parseTrackListLogged(body, "tracks", false, "artist top tracks"));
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
    if (token == null || token.isBlank()) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    String url =
        apiUrl
            + "/search?q=genre:"
            + SpotifyJson.enc("\"" + genre + "\"")
            + "&type=track&limit="
            + limit
            + "&market="
            + SpotifyJson.enc(market);

    return getJson(
            CompletableFuture.completedFuture(token),
            url,
            10,
            SpotifyHttp.Feature.GENRE_SEARCH,
            tokenStore::forceRefreshClientToken)
        .thenCompose(
            response -> {
              int status = response.statusCode();
              if (status == 200 && response.body() != null) {
                JsonObject root = parseJsonLogged(response.body(), "genre search tracks");
                JsonArray items =
                    SpotifyJson.objArray(SpotifyJson.objChild(root, "tracks"), "items");
                return CompletableFuture.completedFuture(SpotifyJson.parseTrackList(items, false));
              }
              if (status == 400 && allowRetryOn400 && limit > 4) {
                return executeGenreSearch(genre, Math.max(1, limit / 2), token, false);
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
    String url =
        apiUrl
            + "/me/top/artists?time_range="
            + SpotifyJson.enc(timeRange != null ? timeRange : "medium_term")
            + "&limit=50";
    return fetchList(
        SpotifyHttp.Feature.USER_TOP_ARTISTS,
        () -> getUserToken(playerUuid),
        () -> tokenStore.forceRefreshUserToken(playerUuid),
        url,
        15,
        body -> SpotifyJson.parseArtistSummaries(body, "items", true));
  }

  public CompletableFuture<List<SpotifyArtistSummary>> fetchRelatedArtists(
      UUID playerUuid, String artistId) {
    if (artistId == null || artistId.isBlank()) {
      return CompletableFuture.completedFuture(Collections.emptyList());
    }
    boolean hasUserAuth = hasUserAuthorization(playerUuid);
    String url = apiUrl + "/artists/" + SpotifyJson.enc(artistId) + "/related-artists";
    return fetchList(
        SpotifyHttp.Feature.RELATED_ARTISTS,
        hasUserAuth ? () -> getUserToken(playerUuid) : this::getClientToken,
        hasUserAuth
            ? () -> tokenStore.forceRefreshUserToken(playerUuid)
            : tokenStore::forceRefreshClientToken,
        url,
        10,
        body -> SpotifyJson.parseArtistSummaries(body, "artists", false));
  }

  private static void ingestGenreWeights(
      PlayerTasteProfile profile, List<SpotifyArtistSummary> artists, double baseWeight) {
    int total = Math.max(1, artists.size());
    for (int i = 0; i < artists.size(); i++) {
      double weight = baseWeight * (1.0 - ((double) i / total) * 0.5);
      profile.ingestSpotifyArtistGenres(artists.get(i).genres(), weight);
    }
  }

  @SuppressWarnings("deprecation")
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
                if (plugin.recommendations() != null) {
                  PlayerTasteProfile profile = plugin.recommendations().getOrCreateProfile(uuid);
                  profile.ingestSpotifyArtists(
                      st.stream().map(SpotifyArtistSummary::name).toList(),
                      mt.stream().map(SpotifyArtistSummary::name).toList());

                  // Ingest real Spotify micro-genres from top artists (idempotent, rank-weighted)
                  profile.clearSpotifyGenreMass();
                  ingestGenreWeights(profile, st, 1.0);
                  ingestGenreWeights(profile, mt, 0.7);

                  plugin.recommendations().saveProfile(uuid);
                  if (plugin.recommendations().genreResolver() != null) {
                    plugin.recommendations().genreResolver().warmTopArtists(profile, 50);
                  }

                  plugin
                      .getLogger()
                      .info(
                          "[VibesInDev] Ingested "
                              + (st.size() + mt.size())
                              + " Spotify top artists and expanded related artist lineage for "
                              + player.getName()
                              + ".");
                  String syncMessage =
                      ChatColor.GREEN
                          + "✔ "
                          + ChatColor.WHITE
                          + "Spotify taste profile synchronized ("
                          + st.size()
                          + " recent favorite artists + band/solo lineage).";
                  Runnable sendSyncMessage =
                      () -> {
                        if (player.isOnline()) player.sendMessage(syncMessage);
                      };
                  Server server = plugin.getServer();
                  if (server != null
                      && server.getScheduler() != null
                      && !server.isPrimaryThread()) {
                    server.getScheduler().runTask(plugin, sendSyncMessage);
                  } else {
                    sendSyncMessage.run();
                  }
                }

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
    int lim = Math.max(1, Math.min(limit, 50));
    String url =
        apiUrl
            + "/me/top/tracks?time_range="
            + SpotifyJson.enc(timeRange != null ? timeRange : "medium_term")
            + "&limit="
            + lim;
    return fetchList(
        SpotifyHttp.Feature.USER_TOP_TRACKS,
        () -> getUserToken(playerUuid),
        () -> tokenStore.forceRefreshUserToken(playerUuid),
        url,
        10,
        body -> parseTrackListLogged(body, "items", false, "user top tracks"));
  }

  private CompletableFuture<List<Track>> fetchWrappedTrackList(
      UUID playerUuid, SpotifyHttp.Feature feature, String path, int limit, String label) {
    int lim = Math.max(1, Math.min(limit, 50));
    return fetchList(
        feature,
        () -> getUserToken(playerUuid),
        () -> tokenStore.forceRefreshUserToken(playerUuid),
        apiUrl + path + "?limit=" + lim,
        10,
        body -> parseTrackListLogged(body, "items", true, label));
  }

  public CompletableFuture<List<Track>> fetchUserSavedTracks(UUID playerUuid, int limit) {
    return fetchWrappedTrackList(
        playerUuid,
        SpotifyHttp.Feature.USER_SAVED_TRACKS,
        "/me/tracks",
        limit,
        "user saved tracks");
  }

  public CompletableFuture<List<Track>> fetchUserRecentlyPlayed(UUID playerUuid, int limit) {
    return fetchWrappedTrackList(
        playerUuid,
        SpotifyHttp.Feature.USER_RECENTLY_PLAYED,
        "/me/player/recently-played",
        limit,
        "user recently played");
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

                if (!st.isEmpty()) plugin.cache().savePlayerSpotifyTracks(playerUuid, "top_short", st);
                if (!mt.isEmpty()) plugin.cache().savePlayerSpotifyTracks(playerUuid, "top_medium", mt);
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
}
