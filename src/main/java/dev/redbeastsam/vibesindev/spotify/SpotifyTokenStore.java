package dev.redbeastsam.vibesindev.spotify;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient.UserSession;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class SpotifyTokenStore {
  private static final String DEFAULT_ACCOUNTS_URL = "https://accounts.spotify.com";
  private static final Set<PosixFilePermission> OWNER_ONLY_PERMS =
      PosixFilePermissions.fromString("rw-------");

  private final VibesInDevPlugin plugin;
  private final HttpClient http;
  private final File usersDir;
  private final String clientId;
  private final String clientSecret;
  private final String accountsUrl;
  private final Map<UUID, UserSession> userSessions = new ConcurrentHashMap<>();

  private volatile String clientToken;
  private volatile long clientTokenExpiresAt;
  private volatile String userAccessToken;
  private volatile String userRefreshToken;
  private volatile long userTokenExpiresAt;

  SpotifyTokenStore(
      VibesInDevPlugin plugin,
      HttpClient http,
      File usersDir,
      String clientId,
      String clientSecret) {
    this(plugin, http, usersDir, clientId, clientSecret, DEFAULT_ACCOUNTS_URL);
  }

  SpotifyTokenStore(
      VibesInDevPlugin plugin,
      HttpClient http,
      File usersDir,
      String clientId,
      String clientSecret,
      String accountsUrl) {
    this.plugin = plugin;
    this.http = http;
    this.usersDir = usersDir;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.accountsUrl = accountsUrl != null ? accountsUrl : DEFAULT_ACCOUNTS_URL;
  }

  void setLegacyUserTokens(String access, String refresh, long expiresAt) {
    this.userAccessToken = access;
    this.userRefreshToken = refresh;
    this.userTokenExpiresAt = expiresAt;
  }

  boolean isConfigured() {
    return clientId != null && !clientId.isBlank() && clientSecret != null && !clientSecret.isBlank();
  }

  synchronized void loadAllUserSessions() {
    // 1. Load per-player sessions from spotify_users/<uuid>.properties

    if (usersDir.isDirectory()) {
      File[] files = usersDir.listFiles((dir, name) -> name.endsWith(".properties"));

      if (files != null) {
        for (File f : files) {
          try {
            String name = f.getName().replace(".properties", "");

            UUID uuid = UUID.fromString(name);

            Properties props = new Properties();

            try (FileInputStream in = new FileInputStream(f)) {
              props.load(in);
            }

            String access = props.getProperty("access_token");

            String refresh = props.getProperty("refresh_token");

            long expires = Long.parseLong(props.getProperty("expires_at", "0"));

            if (access != null && !access.isBlank()) {
              userSessions.put(uuid, new UserSession(access, refresh, expires));
            }
          } catch (Exception ignored) {
          }
        }
      }
    }

    // 2. Load legacy single-token fallback if present

    if (plugin != null && plugin.getDataFolder() != null) {
      try {
        File legacy = new File(plugin.getDataFolder(), ".spotify_tokens");

        if (legacy.exists()) {
          Properties props = new Properties();

          try (FileInputStream in = new FileInputStream(legacy)) {
            props.load(in);
          }

          String access = props.getProperty("access_token");

          String refresh = props.getProperty("refresh_token");

          String expires = props.getProperty("expires_at");

          if (access != null && !access.isBlank()) {
            this.userAccessToken = access;
          }

          if (refresh != null && !refresh.isBlank()) {
            this.userRefreshToken = refresh;
          }

          if (expires != null) {
            try {
              this.userTokenExpiresAt = Long.parseLong(expires);
            } catch (NumberFormatException ignored) {
            }
          }
        }
      } catch (Exception ignored) {
      }
    }

    if (!userSessions.isEmpty() && plugin != null && plugin.getLogger() != null) {
      plugin
          .getLogger()
          .info(
              "[VibesInDev] Loaded "
                  + userSessions.size()
                  + " authenticated Spotify user session(s).");
    }
  }

  synchronized void saveUserSession(UUID playerUuid, UserSession session) {
    if (playerUuid == null || session == null) return;

    userSessions.put(playerUuid, session);

    try {
      if (!usersDir.exists()) usersDir.mkdirs();

      File file = new File(usersDir, playerUuid.toString() + ".properties");

      Properties props = new Properties();

      if (session.accessToken() != null) props.setProperty("access_token", session.accessToken());

      if (session.refreshToken() != null)
        props.setProperty("refresh_token", session.refreshToken());

      props.setProperty("expires_at", String.valueOf(session.expiresAt()));

      props.setProperty("updated_at", String.valueOf(System.currentTimeMillis()));

      writePropertiesOwnerOnly(file, props, "Spotify User Session: " + playerUuid);
    } catch (Exception e) {
      if (plugin != null && plugin.getLogger() != null) {
        plugin
            .getLogger()
            .warning("[VibesInDev] Could not save user Spotify session: " + e.getMessage());
      }
    }
  }

  synchronized boolean logoutPlayer(UUID playerUuid) {
    if (playerUuid == null) return false;

    UserSession removed = userSessions.remove(playerUuid);

    File file = new File(usersDir, playerUuid.toString() + ".properties");
    boolean deleted = false;
    try {
      deleted = Files.deleteIfExists(file.toPath());
    } catch (IOException e) {
      if (plugin != null && plugin.getLogger() != null) {
        plugin
            .getLogger()
            .warning("[VibesInDev] Could not delete user Spotify session: " + e.getMessage());
      }
    }

    return removed != null || deleted;
  }

  synchronized void saveTokens() {
    if (plugin == null || plugin.getDataFolder() == null) return;
    try {
      File dir = plugin.getDataFolder();

      if (!dir.exists()) dir.mkdirs();

      File file = new File(dir, ".spotify_tokens");

      Properties props = new Properties();

      if (userAccessToken != null) props.setProperty("access_token", userAccessToken);

      if (userRefreshToken != null) props.setProperty("refresh_token", userRefreshToken);

      props.setProperty("expires_at", String.valueOf(userTokenExpiresAt));

      writePropertiesOwnerOnly(file, props, "Spotify OAuth Tokens");
    } catch (Exception ignored) {
    }
  }

  private static void writePropertiesOwnerOnly(File file, Properties props, String comment)
      throws IOException {
    Path path = file.toPath();
    if (!Files.exists(path)) {
      try {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(OWNER_ONLY_PERMS));
      } catch (UnsupportedOperationException | FileAlreadyExistsException ignored) {
      }
    }
    try (OutputStream out = Files.newOutputStream(path)) {
      props.store(out, comment);
    }
    try {
      Files.setPosixFilePermissions(path, OWNER_ONLY_PERMS);
    } catch (UnsupportedOperationException ignored) {
      // Non-POSIX filesystems (e.g., Windows) do not support POSIX file permissions
    }
  }

  boolean hasUserAuthorization(UUID playerUuid) {
    if (playerUuid == null) {
      return false;
    }
    UserSession session = userSessions.get(playerUuid);
    if (session == null) {
      return false;
    }
    boolean hasValidAccess =
        session.accessToken() != null
            && !session.accessToken().isBlank()
            && System.currentTimeMillis() < session.expiresAt();
    boolean hasRefresh = session.refreshToken() != null && !session.refreshToken().isBlank();
    return hasValidAccess || hasRefresh;
  }

  @SuppressWarnings("null")

  CompletableFuture<String> getClientToken() {
    if (!isConfigured()) {
      return CompletableFuture.failedFuture(
          new IllegalStateException(
              "Spotify is not configured. Set client-id and client-secret in config.yml."));
    }

    if (clientToken != null && System.currentTimeMillis() < clientTokenExpiresAt) {
      return CompletableFuture.completedFuture(clientToken);
    }

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            String body = "grant_type=client_credentials";

            HttpRequest request =
                HttpRequest.newBuilder()
                    .uri(URI.create(accountsUrl + "/api/token"))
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
              if (plugin != null && plugin.getLogger() != null) {
                plugin
                    .getLogger()
                    .severe(
                        "[VibesInDev] Spotify client credentials failed (HTTP "
                            + response.statusCode()
                            + "). Check client-id and client-secret in config.yml. Body: "
                            + response.body().substring(0, Math.min(200, response.body().length())));
              }

              throw new IOException(
                  "Spotify token request returned HTTP "
                      + response.statusCode()
                      + " — check client-id and client-secret in config.yml");
            }

            clientToken = SpotifyJson.string(response.body(), "access_token");

            if (clientToken == null || clientToken.isBlank()) {
              if (plugin != null && plugin.getLogger() != null) {
                plugin
                    .getLogger()
                    .severe(
                        "[VibesInDev] Spotify returned no access_token. Body: "
                            + response.body().substring(0, Math.min(200, response.body().length())));
              }

              throw new IOException(
                  "Spotify returned no access token — check client-id and client-secret in"
                      + " config.yml");
            }

            long expiresIn = SpotifyJson.numberLong(response.body(), "expires_in", 3600);

            clientTokenExpiresAt =
                System.currentTimeMillis() + Math.max(60, expiresIn - 60) * 1000L;

            return clientToken;
          } catch (IOException | InterruptedException e) {
            throw new RuntimeException("Could not authenticate with Spotify", e);
          }
        });
  }

  void invalidateClientToken() {
    this.clientToken = null;
    this.clientTokenExpiresAt = 0L;
  }

  CompletableFuture<String> forceRefreshClientToken() {
    invalidateClientToken();
    return getClientToken();
  }

  CompletableFuture<String> forceRefreshUserToken(UUID playerUuid) {
    if (playerUuid == null) {
      return CompletableFuture.completedFuture(null);
    }
    UserSession session = userSessions.get(playerUuid);
    if (session != null && session.refreshToken() != null && !session.refreshToken().isBlank()) {
      return refreshUserTokenForPlayer(playerUuid, session);
    }
    return CompletableFuture.completedFuture(null);
  }


  CompletableFuture<String> getUserToken(UUID playerUuid) {
    if (playerUuid != null) {
      UserSession session = userSessions.get(playerUuid);

      if (session != null) {
        if (session.accessToken() != null
            && !session.accessToken().isBlank()
            && System.currentTimeMillis() < session.expiresAt()) {
          return CompletableFuture.completedFuture(session.accessToken());
        }

        if (session.refreshToken() != null && !session.refreshToken().isBlank()) {
          return refreshUserTokenForPlayer(playerUuid, session);
        }
      }
    }

    // Strict per-player token isolation (fixes F13): NEVER fall back to global server token!
    return CompletableFuture.completedFuture(null);
  }

  CompletableFuture<String> refreshUserTokenForPlayer(
      UUID playerUuid, UserSession session) {
    String body = "grant_type=refresh_token&refresh_token=" + SpotifyJson.enc(session.refreshToken());

    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(accountsUrl + "/api/token"))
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

    return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        .thenCompose(
            response -> {
              if (response.statusCode() != 200) {
                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Spotify session expired for player. Run /music spotify login again."));
              }

              String newAccess = SpotifyJson.string(response.body(), "access_token");

              if (newAccess == null || newAccess.isBlank()) {
                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Refreshed Spotify response contained no access_token."));
              }

              String newRefresh = SpotifyJson.string(response.body(), "refresh_token");

              if (newRefresh == null || newRefresh.isBlank()) {
                newRefresh = session.refreshToken();
              }

              long expiresIn = SpotifyJson.numberLong(response.body(), "expires_in", 3600);

              long expiresAt = System.currentTimeMillis() + Math.max(60, expiresIn - 60) * 1000L;

              UserSession updated = new UserSession(newAccess, newRefresh, expiresAt);

              saveUserSession(playerUuid, updated);

              return CompletableFuture.completedFuture(newAccess);
            });
  }

  /**
   * Fetches user's top artists from Spotify: time_range = short_term (4 weeks) or medium_term (6
   * months).
   */

  CompletableFuture<String> getUserToken() {
    if (userAccessToken != null
        && !userAccessToken.isBlank()
        && System.currentTimeMillis() < userTokenExpiresAt) {
      return CompletableFuture.completedFuture(userAccessToken);
    }

    if (userRefreshToken != null && !userRefreshToken.isBlank()) {
      return refreshUserToken();
    }

    return CompletableFuture.failedFuture(
        new IllegalStateException("Spotify login required. Run /music spotify login."));
  }

  CompletableFuture<String> refreshUserToken() {
    String body = "grant_type=refresh_token" + "&refresh_token=" + SpotifyJson.enc(userRefreshToken);

    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(accountsUrl + "/api/token"))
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

    return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        .thenCompose(
            response -> {
              if (response.statusCode() != 200) {
                if (plugin != null && plugin.getLogger() != null) {
                  plugin
                      .getLogger()
                      .warning(
                          "[VibesInDev] Spotify user token refresh failed (HTTP "
                              + response.statusCode()
                              + "). Body: "
                              + response.body());
                }

                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Spotify session expired. Run /music spotify login again."));
              }

              String newAccess = SpotifyJson.string(response.body(), "access_token");

              if (newAccess == null || newAccess.isBlank()) {
                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Refreshed Spotify response contained no access_token."));
              }

              userAccessToken = newAccess;

              String newRefresh = SpotifyJson.string(response.body(), "refresh_token");

              if (newRefresh != null && !newRefresh.isBlank()) {
                userRefreshToken = newRefresh;
              }

              long expiresIn = SpotifyJson.numberLong(response.body(), "expires_in", 3600);

              userTokenExpiresAt =
                  System.currentTimeMillis() + Math.max(60, expiresIn - 60) * 1000L;

              saveTokens();

              if (plugin != null && plugin.getLogger() != null) {
                plugin
                    .getLogger()
                    .info("[VibesInDev] Refreshed Spotify user access token successfully.");
              }

              return CompletableFuture.completedFuture(userAccessToken);
            });
  }

  boolean hasUserAuthorization() {
    return (userAccessToken != null
            && !userAccessToken.isBlank()
            && System.currentTimeMillis() < userTokenExpiresAt)
        || (userRefreshToken != null && !userRefreshToken.isBlank());
  }


}
