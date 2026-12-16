package dev.redbeastsam.vibesindev.spotify;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.logging.Logger;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;

@SuppressWarnings("null")
public class SpotifyAuthServerTest {
  @TempDir Path tempDir;

  private HttpServer accountsServer;
  private int accountsPort;
  private VibesInDevPlugin mockPlugin;
  private FileConfiguration mockConfig;
  private SpotifyTokenStore tokenStore;
  private SpotifyAuthServer authServer;
  private File usersDir;

  @BeforeEach
  void setUp() throws IOException {
    accountsServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    accountsServer.createContext(
        "/api/token",
        exchange -> {
          byte[] body =
              "{\"access_token\":\"user_acc_123\",\"refresh_token\":\"user_ref_456\",\"expires_in\":3600}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
          }
        });
    accountsServer.start();
    accountsPort = accountsServer.getAddress().getPort();

    mockPlugin = mock(VibesInDevPlugin.class);
    mockConfig = mock(FileConfiguration.class);
    when(mockPlugin.getConfig()).thenReturn(mockConfig);
    when(mockPlugin.getDataFolder()).thenReturn(tempDir.toFile());
    when(mockPlugin.getLogger()).thenReturn(Logger.getLogger("SpotifyAuthServerTest"));
    when(mockConfig.getBoolean("spotify.webserver.enabled", true)).thenReturn(false);
    when(mockConfig.getBoolean("recommendations.spotify-sync-on-login", true)).thenReturn(false);

    usersDir = tempDir.resolve("spotify_users").toFile();
    HttpClient http = HttpClient.newHttpClient();
    String accountsUrl = "http://127.0.0.1:" + accountsPort;

    tokenStore =
        new SpotifyTokenStore(mockPlugin, http, usersDir, "client_id", "client_secret", accountsUrl);
    authServer =
        new SpotifyAuthServer(
            mockPlugin,
            http,
            tokenStore,
            "client_id",
            "client_secret",
            "http://127.0.0.1:8888/callback",
            p -> {},
            accountsUrl);
  }

  @AfterEach
  void tearDown() {
    if (authServer != null) {
      authServer.shutdown();
    }
    if (accountsServer != null) {
      accountsServer.stop(0);
    }
  }

  private static Player mockPlayer(UUID uuid) {
    Player p = mock(Player.class);
    when(p.getUniqueId()).thenReturn(uuid);
    when(p.isOnline()).thenReturn(false);
    return p;
  }

  @Test
  void concurrentCallbacksConsumeStateOnlyOnce() throws Exception {
    UUID playerId = UUID.randomUUID();
    Player player = mockPlayer(playerId);
    authServer.putPendingStateForTest("shared-state", playerId, System.currentTimeMillis() + 60_000);
    CountDownLatch start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      java.util.concurrent.Callable<Boolean> attempt = () -> {
        start.await();
        try {
          authServer.consumeValidState("shared-state", player, true);
          return true;
        } catch (SecurityException expected) {
          return false;
        }
      };
      Future<Boolean> first = executor.submit(attempt);
      Future<Boolean> second = executor.submit(attempt);
      start.countDown();
      assertNotEquals(first.get(), second.get(), "Exactly one callback must consume the state");
    }
  }

  @Test
  @DisplayName("randomUrlSafe(16) generates 128-bit Base64URL token")
  void testRandomUrlSafe16Bytes() {
    String state = SpotifyAuthServer.randomUrlSafe(16);
    assertNotNull(state);
    assertEquals(22, state.length(), "16 bytes Base64URL without padding must be 22 chars");
  }

  @Test
  @DisplayName("Missing OAuth state (raw code without state) is rejected with SecurityException")
  void testMissingStateRejected() {
    UUID playerUuid = UUID.randomUUID();
    Player player = mockPlayer(playerUuid);
    authServer.beginLogin(player);

    CompletableFuture<String> future =
        authServer.exchangeCodeForPlayer(player, "AQD_raw_code_without_state");

    ExecutionException ex = assertThrows(ExecutionException.class, future::get);
    assertInstanceOf(SecurityException.class, ex.getCause());
    assertTrue(ex.getCause().getMessage().contains("Missing, expired, or invalid OAuth state"));
    assertFalse(tokenStore.hasUserAuthorization(playerUuid));
  }

  @Test
  @DisplayName("Unknown OAuth state is rejected with SecurityException")
  void testUnknownStateRejected() {
    UUID playerUuid = UUID.randomUUID();
    Player player = mockPlayer(playerUuid);

    CompletableFuture<String> future =
        authServer.exchangeCodeForPlayer(
            player, "http://127.0.0.1:8888/callback?code=AQD123&state=unknown_forged_state");

    ExecutionException ex = assertThrows(ExecutionException.class, future::get);
    assertInstanceOf(SecurityException.class, ex.getCause());
    assertFalse(tokenStore.hasUserAuthorization(playerUuid));
  }

  @Test
  @DisplayName("State belonging to another player is rejected with SecurityException")
  void testWrongPlayerStateRejected() {
    UUID victimUuid = UUID.randomUUID();
    UUID attackerUuid = UUID.randomUUID();
    Player victim = mockPlayer(victimUuid);
    Player attacker = mockPlayer(attackerUuid);

    String authUrl = authServer.beginLogin(victim);
    String victimState =
        SpotifyAuthServer.queryValue(URI.create(authUrl).getRawQuery(), "state");
    assertNotNull(victimState);

    CompletableFuture<String> future =
        authServer.exchangeCodeForPlayer(
            attacker, "http://127.0.0.1:8888/callback?code=AQD123&state=" + victimState);

    ExecutionException ex = assertThrows(ExecutionException.class, future::get);
    assertInstanceOf(SecurityException.class, ex.getCause());
    assertTrue(ex.getCause().getMessage().contains("different player"));
    assertFalse(tokenStore.hasUserAuthorization(attackerUuid));
  }

  @Test
  @DisplayName("Expired OAuth state is rejected with SecurityException")
  void testExpiredStateRejected() {
    UUID playerUuid = UUID.randomUUID();
    Player player = mockPlayer(playerUuid);
    authServer.putPendingStateForTest(
        "expired_state_123", playerUuid, System.currentTimeMillis() - 5_000L);

    CompletableFuture<String> future =
        authServer.exchangeCodeForPlayer(
            player, "http://127.0.0.1:8888/callback?code=AQD123&state=expired_state_123");

    ExecutionException ex = assertThrows(ExecutionException.class, future::get);
    assertInstanceOf(SecurityException.class, ex.getCause());
    assertTrue(ex.getCause().getMessage().contains("Missing, expired, or invalid OAuth state"));
  }

  @Test
  @DisplayName("Valid login binds session only to that player without leaking to legacy global slot")
  void testValidLoginNoCrossPlayerLeak() throws Exception {
    UUID playerAUuid = UUID.randomUUID();
    UUID playerBUuid = UUID.randomUUID();
    Player playerA = mockPlayer(playerAUuid);

    String authUrl = authServer.beginLogin(playerA);
    String state = SpotifyAuthServer.queryValue(URI.create(authUrl).getRawQuery(), "state");

    String result =
        authServer
            .exchangeCodeForPlayer(
                playerA, "http://127.0.0.1:8888/callback?code=valid_code&state=" + state)
            .get();

    assertEquals("Spotify account successfully linked!", result);
    assertTrue(tokenStore.hasUserAuthorization(playerAUuid));
    assertFalse(tokenStore.hasUserAuthorization(playerBUuid));
    assertFalse(
        tokenStore.hasUserAuthorization(),
        "Player login must NOT populate legacy global user tokens");

    // Replaying the same state must fail
    CompletableFuture<String> replay =
        authServer.exchangeCodeForPlayer(
            playerA, "http://127.0.0.1:8888/callback?code=valid_code&state=" + state);
    ExecutionException replayEx = assertThrows(ExecutionException.class, replay::get);
    assertInstanceOf(SecurityException.class, replayEx.getCause());
  }

  @Test
  @DisplayName("handleCallback escapes XSS payloads in error responses and sends HTTP 400/500")
  void testHandleCallbackEscapesXssAndSetsErrorStatus() throws Exception {
    HttpServer callbackTestServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int port = callbackTestServer.getAddress().getPort();
    UUID playerUuid = UUID.randomUUID();
    Player player = mockPlayer(playerUuid);

    HttpClient failingHttp = mock(HttpClient.class);
    when(failingHttp.send(
            ArgumentMatchers.any(HttpRequest.class),
            ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
        .thenThrow(new IOException("<script>alert('xss')</script>"));

    SpotifyAuthServer serverWithFailingHttp =
        new SpotifyAuthServer(
            mockPlugin,
            failingHttp,
            tokenStore,
            "client_id",
            "client_secret",
            "http://127.0.0.1:" + port + "/callback",
            p -> {},
            "http://127.0.0.1:" + accountsPort);

    callbackTestServer.createContext(
        "/callback",
        exchange -> {
          String state = SpotifyAuthServer.queryValue(exchange.getRequestURI().getRawQuery(), "state");
          serverWithFailingHttp.handleCallback(
              exchange, state != null ? state : "expected_state", player, null);
        });
    callbackTestServer.start();

    try {
      HttpClient client = HttpClient.newHttpClient();

      // 1. OAuth error query param with XSS payload -> HTTP 400 + escaped HTML
      HttpResponse<String> errorResp =
          client.send(
              HttpRequest.newBuilder()
                  .uri(
                      URI.create(
                          "http://127.0.0.1:"
                              + port
                              + "/callback?error=%3Cscript%3Ealert(1)%3C/script%3E"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(400, errorResp.statusCode());
      assertFalse(errorResp.body().contains("<script>"));
      assertTrue(errorResp.body().contains("&lt;script&gt;alert(1)&lt;/script&gt;"));

      // 2. Exception during token exchange with XSS message -> HTTP 500 + escaped HTML
      serverWithFailingHttp.putPendingStateForTest(
          "valid_state_xss", playerUuid, System.currentTimeMillis() + 60_000L);
      HttpResponse<String> exceptionResp =
          client.send(
              HttpRequest.newBuilder()
                  .uri(
                      URI.create(
                          "http://127.0.0.1:"
                              + port
                              + "/callback?code=abc&state=valid_state_xss"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(500, exceptionResp.statusCode());
      assertFalse(exceptionResp.body().contains("<script>"));
      assertTrue(exceptionResp.body().contains("&lt;script&gt;alert(&#x27;xss&#x27;)&lt;/script&gt;"));
    } finally {
      callbackTestServer.stop(0);
    }
  }

  @Test
  @DisplayName("hasUserAuthorization(UUID) ignores legacy global tokens and logoutPlayer reports file deletion")
  void testTokenStoreIsolationLogoutAndPermissions() throws Exception {
    UUID playerUuid = UUID.randomUUID();
    tokenStore.setLegacyUserTokens("legacy_acc", "legacy_ref", System.currentTimeMillis() + 60_000L);

    assertTrue(tokenStore.hasUserAuthorization());
    assertFalse(
        tokenStore.hasUserAuthorization(playerUuid),
        "Per-player check must not fall back to legacy global tokens");

    tokenStore.saveUserSession(
        playerUuid,
        new SpotifyClient.UserSession("acc", "ref", System.currentTimeMillis() + 60_000L));
    Path sessionFile = usersDir.toPath().resolve(playerUuid + ".properties");
    assertTrue(Files.exists(sessionFile));

    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      Set<PosixFilePermission> perms = Files.getPosixFilePermissions(sessionFile);
      assertEquals(PosixFilePermissions.fromString("rw-------"), perms);
    }

    // Create a fresh tokenStore (not loaded in memory) to verify logoutPlayer returns true when
    // deleting only the on-disk file
    SpotifyTokenStore freshStore =
        new SpotifyTokenStore(
            mockPlugin,
            HttpClient.newHttpClient(),
            usersDir,
            "client_id",
            "client_secret",
            "http://127.0.0.1:" + accountsPort);
    assertTrue(freshStore.logoutPlayer(playerUuid), "Deleting on-disk file must return true");
    assertFalse(Files.exists(sessionFile));
    assertFalse(freshStore.logoutPlayer(playerUuid), "Second logout must return false");
  }
}
