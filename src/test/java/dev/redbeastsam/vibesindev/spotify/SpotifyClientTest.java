package dev.redbeastsam.vibesindev.spotify;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import org.bukkit.configuration.file.FileConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("null")
public class SpotifyClientTest {
  @TempDir Path tempDir;

  private HttpServer server;
  private int port;
  private VibesInDevPlugin mockPlugin;
  private FileConfiguration mockConfig;
  private SpotifyClient client;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
    port = server.getAddress().getPort();

    mockPlugin = mock(VibesInDevPlugin.class);
    mockConfig = mock(FileConfiguration.class);
    when(mockPlugin.getConfig()).thenReturn(mockConfig);
    when(mockPlugin.getDataFolder()).thenReturn(tempDir.toFile());
    when(mockPlugin.getLogger()).thenReturn(Logger.getLogger("SpotifyClientTest"));
    when(mockConfig.getInt("spotify.playlists.max-tracks", 500)).thenReturn(500);

    String baseUrl = "http://127.0.0.1:" + port;
    client =
        new SpotifyClient(
            mockPlugin,
            HttpClient.newHttpClient(),
            baseUrl,
            baseUrl,
            tempDir.resolve("spotify_users").toFile(),
            "client_id",
            "client_secret",
            "http://127.0.0.1:8888/callback",
            "US");
  }

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.shutdown();
    }
    if (server != null) {
      server.stop(0);
    }
  }

  private static void sendJson(
      com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws IOException {
    byte[] body = json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, body.length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(body);
    }
  }

  @Test
  public void testUserSessionRecord() {
    SpotifyClient.UserSession session =
        new SpotifyClient.UserSession("acc_token", "ref_token", 1234567890L);
    assertEquals("acc_token", session.accessToken());
    assertEquals("ref_token", session.refreshToken());
    assertEquals(1234567890L, session.expiresAt());
  }

  @Test
  public void testPendingStateRecord() {
    UUID player = UUID.randomUUID();
    long exp = System.currentTimeMillis() + 600_000L;
    SpotifyClient.PendingState state = new SpotifyClient.PendingState(player, exp);

    assertEquals(player, state.playerUuid());
    assertEquals(exp, state.expiresAt());
  }

  @Test
  public void testAuthCodeExtractionFromUrl() {
    String testUrl = "http://127.0.0.1:8888/callback?code=AQD123xyz_code&state=random_state_abc";
    java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("[?&]code=([^&#\\s]+)");
    java.util.regex.Matcher matcher = pattern.matcher(testUrl);

    assertTrue(matcher.find());
    assertEquals("AQD123xyz_code", matcher.group(1));

    // When code is passed directly without URL prefix
    String directCode = "AQD123xyz_code";
    assertFalse(pattern.matcher(directCode).find());
  }

  @Test
  public void testCsrfStateBindingWithPlayerUuid() {
    UUID playerUuid = UUID.randomUUID();
    String randomPart = "abc123randomToken";
    String state = randomPart + "_" + playerUuid;

    assertTrue(state.contains("_"));
    String[] parts = state.split("_", 2);
    assertEquals(randomPart, parts[0]);
    assertEquals(playerUuid.toString(), parts[1]);
    assertEquals(playerUuid, UUID.fromString(parts[1]));
  }

  @Test
  @DisplayName("resolvePlaylist and resolveAlbum fail cleanly with IllegalArgumentException on null IDs")
  void testNullPlaylistAndAlbumIdsFailCleanly() {
    CompletableFuture<List<Track>> badPlaylist =
        client.resolvePlaylist("https://open.spotify.com/not-a-playlist/123");
    ExecutionException playlistEx = assertThrows(ExecutionException.class, badPlaylist::get);
    assertInstanceOf(IllegalArgumentException.class, playlistEx.getCause());

    CompletableFuture<List<Track>> nullAlbum = client.resolveAlbum(null);
    ExecutionException albumEx = assertThrows(ExecutionException.class, nullAlbum::get);
    assertInstanceOf(IllegalArgumentException.class, albumEx.getCause());
  }

  @Test
  @DisplayName("parseAlbumItems guards malformed elements and joins multiple artists")
  void testParseAlbumItemsMalformedAndMultiArtist() {
    String json =
        """
        {
          "items": [
            null,
            "not-an-object",
            {
              "id": "tr1",
              "name": "Get Lucky",
              "duration_ms": 248000,
              "artists": [null, "bad", {"name": "Daft Punk"}, {"name": "Pharrell Williams"}]
            },
            {
              "id": "tr2",
              "name": "Solo",
              "duration_ms": 120000,
              "artists": [123]
            }
          ]
        }
        """;

    List<SpotifyTrack> tracks = SpotifyJson.parseAlbumItems(json);
    assertEquals(2, tracks.size());
    assertEquals("Daft Punk, Pharrell Williams", tracks.get(0).artist());
    assertEquals(248L, tracks.get(0).durationSeconds());
    assertEquals("Unknown", tracks.get(1).artist());
  }

  @Test
  @DisplayName("Playlist pagination advances by limit when local/null tracks are skipped and stops on next=null")
  void testPlaylistPaginationWithSkippedLocalTracks() throws Exception {
    List<String> requestedOffsets = Collections.synchronizedList(new ArrayList<>());

    server.createContext(
        "/api/token",
        exchange ->
            sendJson(exchange, 200, "{\"access_token\":\"client_tok\",\"expires_in\":3600}"));

    server.createContext(
        "/playlists/pl123/tracks",
        exchange -> {
          String offset = SpotifyAuthServer.queryValue(exchange.getRequestURI().getRawQuery(), "offset");
          requestedOffsets.add(offset);
          if ("0".equals(offset)) {
            // Page 1: 2 raw items, both local/null -> 0 parsed tracks, but next != null and total=4
            sendJson(
                exchange,
                200,
                """
                {
                  "items": [
                    {"track": {"name": "Local Only 1", "duration_ms": 1000}},
                    {"track": null}
                  ],
                  "limit": 2,
                  "offset": 0,
                  "total": 4,
                  "next": "http://127.0.0.1/playlists/pl123/tracks?offset=2"
                }
                """);
          } else if ("2".equals(offset)) {
            sendJson(
                exchange,
                200,
                """
                {
                  "items": [
                    {"track": {"id": "id1", "name": "Track One", "duration_ms": 180000, "artists": [{"name": "Artist 1"}]}},
                    {"track": {"id": "id2", "name": "Track Two", "duration_ms": 200000, "artists": [{"name": "Artist 2"}]}}
                  ],
                  "limit": 2,
                  "offset": 2,
                  "total": 4,
                  "next": null
                }
                """);
          } else {
            sendJson(exchange, 500, "{}");
          }
        });

    List<Track> tracks =
        client.resolvePlaylist("https://open.spotify.com/playlist/pl123").get();

    assertEquals(List.of("0", "2"), requestedOffsets);
    assertEquals(2, tracks.size());
    assertEquals("Track One", tracks.get(0).title());
    assertEquals("Track Two", tracks.get(1).title());
  }

  @Test
  @DisplayName("Album pagination advances by limit across multiple pages and stops cleanly")
  void testAlbumPagination() throws Exception {
    List<String> requestedOffsets = Collections.synchronizedList(new ArrayList<>());

    server.createContext(
        "/api/token",
        exchange ->
            sendJson(exchange, 200, "{\"access_token\":\"client_tok\",\"expires_in\":3600}"));

    server.createContext(
        "/albums/alb1/tracks",
        exchange -> {
          String offset = SpotifyAuthServer.queryValue(exchange.getRequestURI().getRawQuery(), "offset");
          requestedOffsets.add(offset);
          if ("0".equals(offset)) {
            sendJson(
                exchange,
                200,
                """
                {
                  "items": [
                    {"id": "a1", "name": "Intro", "duration_ms": 60000, "artists": [{"name": "Band"}]},
                    {"id": "a2", "name": "Main", "duration_ms": 180000, "artists": [{"name": "Band"}, {"name": "Guest"}]}
                  ],
                  "limit": 2,
                  "offset": 0,
                  "total": 3,
                  "next": "http://127.0.0.1/albums/alb1/tracks?offset=2"
                }
                """);
          } else if ("2".equals(offset)) {
            sendJson(
                exchange,
                200,
                """
                {
                  "items": [
                    {"id": "a3", "name": "Outro", "duration_ms": 90000, "artists": [{"name": "Band"}]}
                  ],
                  "limit": 2,
                  "offset": 2,
                  "total": 3,
                  "next": null
                }
                """);
          } else {
            sendJson(exchange, 500, "{}");
          }
        });

    List<Track> tracks = client.resolveAlbum("https://open.spotify.com/album/alb1").get();

    assertEquals(List.of("0", "2"), requestedOffsets);
    assertEquals(3, tracks.size());
    assertEquals("Band, Guest", tracks.get(1).artist());
  }

  @Test
  @DisplayName("Public catalog lookups use client credentials without leaking another player's token and retry on 401")
  void testClientToken401RetryAndNoUserTokenLeak() throws Exception {
    AtomicInteger tokenRequests = new AtomicInteger(0);
    List<String> seenAuthHeaders = Collections.synchronizedList(new ArrayList<>());

    // Even if legacy global tokens or another player's session exist, resolveTrack must use client token
    client
        .getTokenStore()
        .setLegacyUserTokens("leaked_user_tok", "leaked_ref", System.currentTimeMillis() + 60_000L);
    client.saveUserSession(
        UUID.randomUUID(),
        new SpotifyClient.UserSession(
            "other_player_tok", "other_ref", System.currentTimeMillis() + 60_000L));

    server.createContext(
        "/api/token",
        exchange -> {
          int call = tokenRequests.incrementAndGet();
          String tok = call == 1 ? "stale_client_tok" : "fresh_client_tok";
          sendJson(exchange, 200, "{\"access_token\":\"" + tok + "\",\"expires_in\":3600}");
        });

    server.createContext(
        "/tracks/tr99",
        exchange -> {
          String auth = exchange.getRequestHeaders().getFirst("Authorization");
          seenAuthHeaders.add(auth);
          if ("Bearer stale_client_tok".equals(auth)) {
            exchange.sendResponseHeaders(401, -1);
          } else if ("Bearer fresh_client_tok".equals(auth)) {
            sendJson(
                exchange,
                200,
                "{\"id\":\"tr99\",\"name\":\"Recovered Song\",\"duration_ms\":210000,\"artists\":[{\"name\":\"Artist\"}]}");
          } else {
            exchange.sendResponseHeaders(403, -1);
          }
        });

    Track track = client.resolveTrack("https://open.spotify.com/track/tr99").get();

    assertEquals("Recovered Song", track.title());
    assertEquals(
        List.of("Bearer stale_client_tok", "Bearer fresh_client_tok"), seenAuthHeaders);
    assertEquals(2, tokenRequests.get());
  }

  @Test
  @DisplayName("429 Retry-After trips SpotifyHttp circuit breaker in SpotifyClient and null user tokens are guarded")
  void test429CircuitBreakerAndNullTokenGuards() throws Exception {
    AtomicInteger searchHits = new AtomicInteger(0);
    AtomicInteger topArtistHits = new AtomicInteger(0);

    server.createContext(
        "/api/token",
        exchange ->
            sendJson(exchange, 200, "{\"access_token\":\"client_tok\",\"expires_in\":3600}"));

    server.createContext(
        "/search",
        exchange -> {
          searchHits.incrementAndGet();
          exchange.getResponseHeaders().add("Retry-After", "5");
          exchange.sendResponseHeaders(429, -1);
        });

    server.createContext(
        "/me/top/artists",
        exchange -> {
          topArtistHits.incrementAndGet();
          sendJson(exchange, 200, "{\"items\":[]}");
        });

    // Unauthorized player must NOT trigger an HTTP call with "Bearer null"
    UUID unauthedPlayer = UUID.randomUUID();
    assertTrue(client.fetchUserTopArtistSummaries(unauthedPlayer, "medium_term").get().isEmpty());
    assertTrue(client.fetchRelatedArtists(unauthedPlayer, "artist123").get().isEmpty());
    assertEquals(0, topArtistHits.get());

    // First genre search hits 429 and trips breaker
    assertTrue(client.searchGenreTracks("synthwave", 10).get().isEmpty());
    assertTrue(client.getSpotifyHttp().isRateLimited());
    assertEquals(1, searchHits.get());

    // Immediate second call is blocked locally by circuit breaker without hitting server
    assertTrue(client.searchGenreTracks("indie", 10).get().isEmpty());
    assertEquals(1, searchHits.get());
  }
}
