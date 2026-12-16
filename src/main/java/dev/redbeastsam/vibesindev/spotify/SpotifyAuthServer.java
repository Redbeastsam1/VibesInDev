package dev.redbeastsam.vibesindev.spotify;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient.PendingState;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient.UserSession;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

final class SpotifyAuthServer {
  private static final String DEFAULT_ACCOUNTS_URL = "https://accounts.spotify.com";
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final String INVALID_STATE_MSG =
      "Missing, expired, or invalid OAuth state. Run /music spotify login and paste the full"
          + " callback URL.";

  private record PendingFragment(String fragment, long expireTimestamp) {}

  private final VibesInDevPlugin plugin;
  private final HttpClient http;
  private final SpotifyTokenStore tokenStore;
  private final String clientId;
  private final String clientSecret;
  private final String redirectUri;
  private final String accountsUrl;
  private final Consumer<Player> onLoginSync;
  private final Map<String, PendingState> pendingStates = new ConcurrentHashMap<>();
  private final Map<UUID, PendingFragment> pendingCodeFragments = new ConcurrentHashMap<>();
  private HttpServer callbackServer;

  SpotifyAuthServer(
      VibesInDevPlugin plugin,
      HttpClient http,
      SpotifyTokenStore tokenStore,
      String clientId,
      String clientSecret,
      String redirectUri,
      Consumer<Player> onLoginSync) {
    this(
        plugin,
        http,
        tokenStore,
        clientId,
        clientSecret,
        redirectUri,
        onLoginSync,
        DEFAULT_ACCOUNTS_URL);
  }

  SpotifyAuthServer(
      VibesInDevPlugin plugin,
      HttpClient http,
      SpotifyTokenStore tokenStore,
      String clientId,
      String clientSecret,
      String redirectUri,
      Consumer<Player> onLoginSync,
      String accountsUrl) {
    this.plugin = plugin;
    this.http = http;
    this.tokenStore = tokenStore;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.redirectUri = redirectUri;
    this.onLoginSync = onLoginSync;
    this.accountsUrl = accountsUrl != null ? accountsUrl : DEFAULT_ACCOUNTS_URL;
  }

  void putPendingStateForTest(String state, UUID playerUuid, long expiresAt) {
    pendingStates.put(state, new PendingState(playerUuid, expiresAt));
  }

  private void evictExpiredPending() {
    long now = System.currentTimeMillis();
    pendingStates.entrySet().removeIf(entry -> entry.getValue().expiresAt() < now);
    pendingCodeFragments.entrySet().removeIf(entry -> entry.getValue().expireTimestamp() < now);
  }

  private void stopCallbackServerIfMatches(HttpServer expectedServer) {
    HttpServer toStop = null;
    synchronized (this) {
      if (expectedServer == null || callbackServer == expectedServer) {
        toStop = callbackServer;
        callbackServer = null;
      }
    }
    if (toStop != null) {
      try {
        toStop.stop(0);
      } catch (Exception ignored) {
      }
    }
  }

  static String escapeHtml(String input) {
    if (input == null) return "";
    return input
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#x27;");
  }

  synchronized String beginLogin(Player player) {
    if (!tokenStore.isConfigured()) {
      throw new IllegalStateException("Spotify client-id and client-secret are not configured.");
    }

    try {
      evictExpiredPending();
      stopCallbackServerIfMatches(null);

      URI redirect = URI.create(redirectUri);
      String state = randomUrlSafe(16);
      // Cache state for anti-CSRF validation (valid for 10 minutes)
      pendingStates.put(
          state,
          new PendingState(
              player != null ? player.getUniqueId() : null,
              System.currentTimeMillis() + 600_000L));

      // Dual-mode webserver: only start local HttpServer if enabled in config
      if (plugin != null
          && plugin.getConfig() != null
          && plugin.getConfig().getBoolean("spotify.webserver.enabled", true)) {
        try {
          int port = redirect.getPort() > 0 ? redirect.getPort() : 8888;
          String bindAddress =
              plugin.getConfig().getString("spotify.webserver.bind-address", "127.0.0.1");
          final HttpServer serverInstance =
              HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
          callbackServer = serverInstance;
          serverInstance.createContext(
              redirect.getPath(),
              exchange -> handleCallback(exchange, state, player, serverInstance));
          serverInstance.start();

          // Auto-shutdown callback server after timeout to prevent lingering open sockets
          long timeoutSec = plugin.getConfig().getLong("spotify.webserver.timeout-seconds", 120);
          if (plugin.getServer() != null && plugin.getServer().getScheduler() != null) {
            plugin
                .getServer()
                .getScheduler()
                .runTaskLater(
                    plugin,
                    () -> stopCallbackServerIfMatches(serverInstance),
                    timeoutSec * 20L);
          }
        } catch (Exception e) {
          if (plugin.getLogger() != null) {
            plugin
                .getLogger()
                .warning(
                    "[VibesInDev] Could not start local Spotify HTTP callback server: "
                        + e.getMessage()
                        + ". Fallback: use /music spotify code <paste>.");
          }
        }
      }

      String scope =
          "playlist-read-private playlist-read-collaborative user-top-read"
              + " user-read-recently-played user-library-read";
      return accountsUrl
          + "/authorize?client_id="
          + SpotifyJson.enc(clientId)
          + "&response_type=code"
          + "&redirect_uri="
          + SpotifyJson.enc(redirectUri)
          + "&scope="
          + SpotifyJson.enc(scope)
          + "&state="
          + SpotifyJson.enc(state);
    } catch (Exception e) {
      throw new IllegalStateException(
          "Could not generate Spotify authorization URL: " + e.getMessage(), e);
    }
  }

  void handleCallback(
      HttpExchange exchange, String expectedState, Player player, HttpServer serverInstance)
      throws IOException {
    String query = exchange.getRequestURI().getRawQuery();
    String code = queryValue(query, "code");
    String state = queryValue(query, "state");
    String error = queryValue(query, "error");

    String response;
    int statusCode;
    if (error != null) {
      statusCode = 400;
      response = "Spotify authorization failed: " + escapeHtml(error);
    } else if (code == null
        || code.isBlank()
        || expectedState == null
        || !expectedState.equals(state)) {
      statusCode = 400;
      response = "Spotify authorization failed: invalid callback.";
    } else {
      try {
        exchangeTokenForState(code, state, player);
        statusCode = 200;
        response =
            "<!DOCTYPE html><html><body"
                + " style='font-family:sans-serif;text-align:center;padding:50px;background:#121212;color:#1DB954;'><h2>Spotify"
                + " Connected Successfully!</h2><p style='color:#ffffff;'>You can close this"
                + " browser tab and return to Minecraft.</p></body></html>";
      } catch (SecurityException | IllegalArgumentException e) {
        statusCode = 400;
        response = "Spotify authorization failed: " + escapeHtml(e.getMessage());
      } catch (Exception e) {
        statusCode = 500;
        response = "Spotify authorization failed: " + escapeHtml(e.getMessage());
      }
    }

    byte[] body = response.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
    exchange.sendResponseHeaders(statusCode, body.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(body);
    }
    stopCallbackServerIfMatches(serverInstance);
  }

  PendingState consumeValidState(String state, Player player, boolean requirePlayer) {
    if (state == null || state.isBlank()) {
      throw new SecurityException(INVALID_STATE_MSG);
    }
    PendingState ps = pendingStates.get(state);
    if (ps == null) {
      throw new SecurityException(INVALID_STATE_MSG);
    }
    if (ps.expiresAt() < System.currentTimeMillis()) {
      pendingStates.remove(state, ps);
      throw new SecurityException(INVALID_STATE_MSG);
    }
    if (ps.playerUuid() != null
        && (requirePlayer
            ? (player == null || !ps.playerUuid().equals(player.getUniqueId()))
            : (player != null && !ps.playerUuid().equals(player.getUniqueId())))) {
      throw new SecurityException(
          "Anti-CSRF validation failed: this code belongs to a different player!");
    }
    if (!pendingStates.remove(state, ps)) {
      throw new SecurityException(INVALID_STATE_MSG);
    }
    return ps;
  }

  private HttpResponse<String> postAuthCode(String code) throws IOException, InterruptedException {
    String body =
        "grant_type=authorization_code&code="
            + SpotifyJson.enc(code)
            + "&redirect_uri="
            + SpotifyJson.enc(redirectUri);
    return SpotifyTokenStore.postTokenForm(http, accountsUrl, clientId, clientSecret, body);
  }

  private static UserSession parseAccessSession(String body) throws IOException {
    UserSession session = SpotifyJson.parseTokenResponse(body, null);
    if (session.accessToken() == null || session.accessToken().isBlank()) {
      throw new IOException("Spotify response contained no access_token.");
    }
    return session;
  }

  private void triggerLoginSync(Player player) {
    if (player != null
        && plugin != null
        && plugin.getConfig() != null
        && plugin.getConfig().getBoolean("recommendations.spotify-sync-on-login", true)
        && onLoginSync != null) {
      onLoginSync.accept(player);
    }
  }

  /**
   * Universal zero-port-forwarding token exchange.
   *
   * <p>Accepts either a raw code string or the full redirect URL pasted from the player's browser.
   */
  synchronized CompletableFuture<String> exchangeCodeForPlayer(
      Player player, String rawCodeOrUrl) {
    if (!tokenStore.isConfigured()) {
      return CompletableFuture.failedFuture(new IllegalStateException("Spotify is not configured."));
    }
    if (rawCodeOrUrl == null || rawCodeOrUrl.isBlank()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Authorization code cannot be empty."));
    }

    evictExpiredPending();
    String input = rawCodeOrUrl.trim();
    UUID pId = player != null ? player.getUniqueId() : null;

    if (pId != null && (input.startsWith("append ") || input.startsWith("+"))) {
      String fragment =
          input.startsWith("append ") ? input.substring(7).trim() : input.substring(1).trim();
      PendingFragment pf = pendingCodeFragments.remove(pId);
      if (pf != null && System.currentTimeMillis() < pf.expireTimestamp()) {
        input = pf.fragment() + fragment;
      }
    }

    final String savedInput = input;
    String code = input;
    String state = null;
    if (input.contains("?") || input.contains("code=") || input.contains("state=")) {
      String queryPart = input.contains("?") ? input.substring(input.indexOf('?') + 1) : input;
      int hashIdx = queryPart.indexOf('#');
      if (hashIdx >= 0) {
        queryPart = queryPart.substring(0, hashIdx);
      }
      code = queryValue(queryPart, "code");
      state = queryValue(queryPart, "state");
    }

    if (code == null || code.isBlank()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Could not extract authorization code from input."));
    }

    try {
      consumeValidState(state, player, true);
    } catch (SecurityException ex) {
      return CompletableFuture.failedFuture(ex);
    }

    final String finalCode = code;
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            HttpResponse<String> response = postAuthCode(finalCode);
            if (response.statusCode() != 200) {
              if (pId != null) {
                pendingCodeFragments.put(
                    pId, new PendingFragment(savedInput, System.currentTimeMillis() + 600_000L));
              }
              throw new IOException(
                  "Spotify token exchange failed (HTTP "
                      + response.statusCode()
                      + "): "
                      + response.body());
            }
            if (pId != null) {
              pendingCodeFragments.remove(pId);
            }

            UserSession session = parseAccessSession(response.body());
            if (player != null) {
              tokenStore.saveUserSession(player.getUniqueId(), session);
              triggerLoginSync(player);
            }
            return "Spotify account successfully linked!";
          } catch (Exception e) {
            throw new RuntimeException(
                "Failed to exchange Spotify authorization code: " + e.getMessage(), e);
          }
        });
  }

  @SuppressWarnings("deprecation")
  private void exchangeTokenForState(String code, String state, Player player)
      throws IOException, InterruptedException {
    evictExpiredPending();
    PendingState ps = consumeValidState(state, player, false);
    UUID targetUuid =
        ps.playerUuid() != null
            ? ps.playerUuid()
            : (player != null ? player.getUniqueId() : null);

    HttpResponse<String> response = postAuthCode(code);
    if (response.statusCode() != 200) {
      throw new IOException("Spotify token request returned HTTP " + response.statusCode());
    }
    UserSession session = parseAccessSession(response.body());

    if (targetUuid != null) {
      tokenStore.saveUserSession(targetUuid, session);
      Player targetPlayer =
          player != null
              ? player
              : (plugin != null && plugin.getServer() != null
                  ? plugin.getServer().getPlayer(targetUuid)
                  : null);
      if (targetPlayer != null
          && targetPlayer.isOnline()
          && plugin != null
          && plugin.getServer() != null
          && plugin.getServer().getScheduler() != null) {
        plugin
            .getServer()
            .getScheduler()
            .runTask(
                plugin,
                () -> {
                  targetPlayer.sendMessage(
                      ChatColor.GREEN
                          + "✔ "
                          + ChatColor.WHITE
                          + "Spotify account successfully linked!");
                  triggerLoginSync(targetPlayer);
                });
      }
    }
  }

  static String queryValue(String query, String key) {
    if (query == null) return null;
    for (String part : query.split("&")) {
      String[] pieces = part.split("=", 2);
      if (pieces.length == 2 && pieces[0].equals(key)) {
        return URLDecoder.decode(pieces[1], StandardCharsets.UTF_8);
      }
    }
    return null;
  }

  static String randomUrlSafe(int bytes) {
    byte[] data = new byte[bytes];
    SECURE_RANDOM.nextBytes(data);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
  }

  void shutdown() {
    stopCallbackServerIfMatches(null);
  }
}
