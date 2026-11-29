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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

final class SpotifyAuthServer {
  private static final String ACCOUNTS_URL = "https://accounts.spotify.com";

  private record PendingFragment(String fragment, long expireTimestamp) {}

  private final VibesInDevPlugin plugin;
  private final HttpClient http;
  private final SpotifyTokenStore tokenStore;
  private final String clientId;
  private final String clientSecret;
  private final String redirectUri;
  private final java.util.function.Consumer<Player> onLoginSync;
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
      java.util.function.Consumer<Player> onLoginSync) {
    this.plugin = plugin;
    this.http = http;
    this.tokenStore = tokenStore;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.redirectUri = redirectUri;
    this.onLoginSync = onLoginSync;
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


  synchronized String beginLogin() {
    return beginLogin(null);
  }

  synchronized String beginLogin(Player player) {
    if (!tokenStore.isConfigured()) {
      throw new IllegalStateException("Spotify client-id and client-secret are not configured.");
    }

    try {
      if (callbackServer != null) {
        callbackServer.stop(0);

        callbackServer = null;
      }

      URI redirect = URI.create(redirectUri);

      String state = randomUrlSafe(8);

      // Cache state for anti-CSRF validation (valid for 10 minutes)

      pendingStates.put(
          state,
          new PendingState(
              player != null ? player.getUniqueId() : null, System.currentTimeMillis() + 600_000L));

      // Dual-mode webserver: only start local HttpServer if enabled in config

      if (plugin.getConfig().getBoolean("spotify.webserver.enabled", true)) {
        try {
          int port = redirect.getPort() > 0 ? redirect.getPort() : 8888;
          String bindAddress =
              plugin.getConfig().getString("spotify.webserver.bind-address", "127.0.0.1");
          callbackServer = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);

          callbackServer.createContext(
              redirect.getPath(), exchange -> handleCallback(exchange, state, player));

          callbackServer.start();

          // Auto-shutdown callback server after 120 seconds to prevent lingering open sockets

          long timeoutSec = plugin.getConfig().getLong("spotify.webserver.timeout-seconds", 120);

          plugin
              .getServer()
              .getScheduler()
              .runTaskLater(
                  plugin,
                  () -> {
                    synchronized (SpotifyAuthServer.this) {
                      if (callbackServer != null) {
                        callbackServer.stop(0);

                        callbackServer = null;
                      }
                    }
                  },
                  timeoutSec * 20L);
        } catch (Exception e) {
          plugin
              .getLogger()
              .warning(
                  "[VibesInDev] Could not start local Spotify HTTP callback server: "
                      + e.getMessage()
                      + ". Fallback: use /music spotify code <paste>.");
        }
      }

      // Expanded read-only scopes for playlists and taste profile ingestion

      String scope =
          "playlist-read-private playlist-read-collaborative user-top-read"
              + " user-read-recently-played user-library-read";

      return ACCOUNTS_URL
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

  private void handleCallback(HttpExchange exchange, String expectedState, Player player)
      throws IOException {
    String query = exchange.getRequestURI().getRawQuery();

    String code = queryValue(query, "code");

    String state = queryValue(query, "state");

    String error = queryValue(query, "error");

    String response;

    if (error != null) {
      response = "Spotify authorization failed: " + escapeHtml(error);
    } else if (code == null || !expectedState.equals(state)) {
      response = "Spotify authorization failed: invalid callback.";
    } else {
      try {
        exchangeTokenForState(code, state, player);

        response =
            "<!DOCTYPE html><html><body"
                + " style='font-family:sans-serif;text-align:center;padding:50px;background:#121212;color:#1DB954;'><h2>Spotify"
                + " Connected Successfully!</h2><p style='color:#ffffff;'>You can close this"
                + " browser tab and return to Minecraft.</p></body></html>";
      } catch (Exception e) {
        response = "Spotify authorization failed: " + e.getMessage();
      }
    }

    byte[] body = response.getBytes(StandardCharsets.UTF_8);

    exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");

    exchange.sendResponseHeaders(200, body.length);

    try (OutputStream out = exchange.getResponseBody()) {
      out.write(body);
    }

    if (callbackServer != null) {
      callbackServer.stop(0);

      callbackServer = null;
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
      return CompletableFuture.failedFuture(
          new IllegalStateException("Spotify is not configured."));
    }

    if (rawCodeOrUrl == null || rawCodeOrUrl.isBlank()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Authorization code cannot be empty."));
    }

    String input = rawCodeOrUrl.trim();

    UUID pId = player != null ? player.getUniqueId() : null;

    if (pId != null && (input.startsWith("append ") || input.startsWith("+"))) {
      String fragment =
          input.startsWith("append ") ? input.substring(7).trim() : input.substring(1).trim();

      PendingFragment pf = pendingCodeFragments.get(pId);

      if (pf != null) {
        if (System.currentTimeMillis() < pf.expireTimestamp()) {
          input = pf.fragment() + fragment;
        }

        pendingCodeFragments.remove(pId);
      }
    }

    final String savedInput = input;
    String code = input;

    String state = null;

    if (input.contains("code=")) {
      code =
          queryValue(input.contains("?") ? input.substring(input.indexOf('?') + 1) : input, "code");

      state =
          queryValue(
              input.contains("?") ? input.substring(input.indexOf('?') + 1) : input, "state");
    }

    if (code == null || code.isBlank()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Could not extract authorization code from input."));
    }

    // Anti-CSRF verification if state is present

    if (state != null) {
      PendingState ps = pendingStates.remove(state);

      if (ps != null && ps.playerUuid() != null && player != null) {
        if (!ps.playerUuid().equals(player.getUniqueId())) {
          return CompletableFuture.failedFuture(
              new SecurityException(
                  "Anti-CSRF validation failed: this code belongs to a different player!"));
        }
      }
    }

    final String finalCode = code;

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            String body =
                "grant_type=authorization_code"
                    + "&code="
                    + SpotifyJson.enc(finalCode)
                    + "&redirect_uri="
                    + SpotifyJson.enc(redirectUri);

            HttpRequest request =
                HttpRequest.newBuilder()
                    .uri(URI.create(ACCOUNTS_URL + "/api/token"))
                    .timeout(Duration.ofSeconds(15))
                    .header(
                        "Authorization",
                        "Basic "
                            + Base64.getEncoder()
                                .encodeToString(
                                    (clientId + ":" + clientSecret)
                                        .getBytes(StandardCharsets.UTF_8)))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> response =
                http.send(request, HttpResponse.BodyHandlers.ofString());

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

            String access = SpotifyJson.string(response.body(), "access_token");

            String refresh = SpotifyJson.string(response.body(), "refresh_token");

            long expiresIn = SpotifyJson.numberLong(response.body(), "expires_in", 3600);

            long expiresAt = System.currentTimeMillis() + Math.max(60, expiresIn - 60) * 1000L;

            if (access == null || access.isBlank()) {
              throw new IOException("Spotify response contained no access_token.");
            }

            UserSession session = new UserSession(access, refresh, expiresAt);

            if (player != null) {
              tokenStore.saveUserSession(player.getUniqueId(), session);

              // Also set legacy fallback
              tokenStore.setLegacyUserTokens(access, refresh, expiresAt);

              // Automatically sync taste profile in background
              if (plugin.getConfig().getBoolean("recommendations.spotify-sync-on-login", true)) {
                onLoginSync.accept(player);
              }
            }

            return "Spotify account successfully linked!";
          } catch (Exception e) {
            throw new RuntimeException(
                "Failed to exchange Spotify authorization code: " + e.getMessage(), e);
          }
        });
  }

  private void exchangeTokenForState(String code, String state, Player player)
      throws IOException, InterruptedException {
    UUID targetUuid = player != null ? player.getUniqueId() : null;

    if (state != null) {
      PendingState ps = pendingStates.remove(state);

      if (ps != null && ps.playerUuid() != null) {
        targetUuid = ps.playerUuid();
      }
    }

    String body =
        "grant_type=authorization_code"
            + "&code="
            + SpotifyJson.enc(code)
            + "&redirect_uri="
            + SpotifyJson.enc(redirectUri);

    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(ACCOUNTS_URL + "/api/token"))
            .timeout(Duration.ofSeconds(15))
            .header(
                "Authorization",
                "Basic "
                    + Base64.getEncoder()
                        .encodeToString(
                            (clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8)))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();

    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

    if (response.statusCode() != 200) {
      throw new IOException("Spotify token request returned HTTP " + response.statusCode());
    }

    String access = SpotifyJson.string(response.body(), "access_token");

    String refresh = SpotifyJson.string(response.body(), "refresh_token");

    long expiresIn = SpotifyJson.numberLong(response.body(), "expires_in", 3600);

    long expiresAt = System.currentTimeMillis() + Math.max(60, expiresIn - 60) * 1000L;

    UserSession session = new UserSession(access, refresh, expiresAt);

    if (targetUuid != null) {
      tokenStore.saveUserSession(targetUuid, session);

      Player targetPlayer = player != null ? player : plugin.getServer().getPlayer(targetUuid);

      if (targetPlayer != null && targetPlayer.isOnline()) {
        final Player p = targetPlayer;

        plugin
            .getServer()
            .getScheduler()
            .runTask(
                plugin,
                () -> {
                  p.sendMessage(
                      ChatColor.GREEN
                          + "✔ "
                          + ChatColor.WHITE
                          + "Spotify account successfully linked!");

                  if (plugin
                      .getConfig()
                      .getBoolean("recommendations.spotify-sync-on-login", true)) {
                    onLoginSync.accept(p);
                  }
                });
      }
    }

    tokenStore.setLegacyUserTokens(access, refresh, expiresAt);
  }


  static String queryValue(String query, String key) {
    if (query == null) {
      return null;
    }

    for (String part : query.split("&")) {
      String[] pieces = part.split("=", 2);

      if (pieces.length == 2 && pieces[0].equals(key)) {
        return java.net.URLDecoder.decode(pieces[1], StandardCharsets.UTF_8);
      }
    }

    return null;
  }


  static String randomUrlSafe(int bytes) {
    byte[] data = new byte[bytes];

    new SecureRandom().nextBytes(data);

    return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
  }

  synchronized void shutdown() {
    if (callbackServer != null) {
      try {
        callbackServer.stop(0);
      } catch (Exception ignored) {
      }
      callbackServer = null;
    }
  }

}
