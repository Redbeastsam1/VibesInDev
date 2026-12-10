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
    return hasText(clientId) && hasText(clientSecret);
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }

  private static Properties loadProperties(File file) {
    if (file == null || !file.exists()) {
      return null;
    }
    Properties props = new Properties();
    try (FileInputStream in = new FileInputStream(file)) {
      props.load(in);
      return props;
    } catch (Exception ignored) {
      return null;
    }
  }

  private static long parseLongOr(String raw, long fallback) {
    if (raw == null) return fallback;
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  synchronized void loadAllUserSessions() {
    if (usersDir.isDirectory()) {
      File[] files = usersDir.listFiles((dir, name) -> name.endsWith(".properties"));
      if (files != null) {
        for (File f : files) {
          try {
            UUID uuid = UUID.fromString(f.getName().replace(".properties", ""));
            Properties props = loadProperties(f);
            if (props == null) continue;
            String access = props.getProperty("access_token");
            String refresh = props.getProperty("refresh_token");
            long expires = parseLongOr(props.getProperty("expires_at"), 0L);
            if (hasText(access)) {
              userSessions.put(uuid, new UserSession(access, refresh, expires));
            }
          } catch (Exception ignored) {
          }
        }
      }
    }

    if (plugin != null && plugin.getDataFolder() != null) {
      Properties props = loadProperties(new File(plugin.getDataFolder(), ".spotify_tokens"));
      if (props != null) {
        String access = props.getProperty("access_token");
        String refresh = props.getProperty("refresh_token");
        if (hasText(access)) this.userAccessToken = access;
        if (hasText(refresh)) this.userRefreshToken = refresh;
        this.userTokenExpiresAt = parseLongOr(props.getProperty("expires_at"), this.userTokenExpiresAt);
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
      File file = new File(usersDir, playerUuid + ".properties");
      Properties props = new Properties();
      if (session.accessToken() != null) props.setProperty("access_token", session.accessToken());
      if (session.refreshToken() != null) {
        props.setProperty("refresh_token", session.refreshToken());
      }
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
    File file = new File(usersDir, playerUuid + ".properties");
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
    if (playerUuid == null) return false;
    UserSession session = userSessions.get(playerUuid);
    if (session == null) return false;
    boolean hasValidAccess =
        hasText(session.accessToken()) && System.currentTimeMillis() < session.expiresAt();
    return hasValidAccess || hasText(session.refreshToken());
  }

  boolean hasUserAuthorization() {
    return (hasText(userAccessToken) && System.currentTimeMillis() < userTokenExpiresAt)
        || hasText(userRefreshToken);
  }

  static HttpRequest buildTokenRequest(
      String accountsUrl, String clientId, String clientSecret, String formBody) {
    String basic =
        Base64.getEncoder()
            .encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
    return HttpRequest.newBuilder()
        .uri(URI.create(accountsUrl + "/api/token"))
        .timeout(Duration.ofSeconds(15))
        .header("Authorization", "Basic " + basic)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(formBody))
        .build();
  }

  static HttpResponse<String> postTokenForm(
      HttpClient http,
      String accountsUrl,
      String clientId,
      String clientSecret,
      String formBody)
      throws IOException, InterruptedException {
    return http.send(
        buildTokenRequest(accountsUrl, clientId, clientSecret, formBody),
        HttpResponse.BodyHandlers.ofString());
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
            HttpResponse<String> response =
                postTokenForm(
                    http, accountsUrl, clientId, clientSecret, "grant_type=client_credentials");
            if (response.statusCode() != 200) {
              if (plugin != null && plugin.getLogger() != null) {
                plugin
                    .getLogger()
                    .severe(
                        "[VibesInDev] Spotify client credentials failed (HTTP "
                            + response.statusCode()
                            + "). Check client-id and client-secret in config.yml. Body: "
                            + response
                                .body()
                                .substring(0, Math.min(200, response.body().length())));
              }
              throw new IOException(
                  "Spotify token request returned HTTP "
                      + response.statusCode()
                      + " — check client-id and client-secret in config.yml");
            }

            UserSession tokenData = SpotifyJson.parseTokenResponse(response.body(), null);
            if (!hasText(tokenData.accessToken())) {
              if (plugin != null && plugin.getLogger() != null) {
                plugin
                    .getLogger()
                    .severe(
                        "[VibesInDev] Spotify returned no access_token. Body: "
                            + response
                                .body()
                                .substring(0, Math.min(200, response.body().length())));
              }
              throw new IOException(
                  "Spotify returned no access token — check client-id and client-secret in"
                      + " config.yml");
            }

            clientToken = tokenData.accessToken();
            clientTokenExpiresAt = tokenData.expiresAt();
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
    if (session != null && hasText(session.refreshToken())) {
      return refreshUserTokenForPlayer(playerUuid, session);
    }
    return CompletableFuture.completedFuture(null);
  }

  CompletableFuture<String> getUserToken(UUID playerUuid) {
    if (playerUuid != null) {
      UserSession session = userSessions.get(playerUuid);
      if (session != null) {
        if (hasText(session.accessToken()) && System.currentTimeMillis() < session.expiresAt()) {
          return CompletableFuture.completedFuture(session.accessToken());
        }
        if (hasText(session.refreshToken())) {
          return refreshUserTokenForPlayer(playerUuid, session);
        }
      }
    }
    // Strict per-player token isolation (fixes F13): NEVER fall back to global server token!
    return CompletableFuture.completedFuture(null);
  }

  CompletableFuture<String> refreshUserTokenForPlayer(UUID playerUuid, UserSession session) {
    String body = "grant_type=refresh_token&refresh_token=" + SpotifyJson.enc(session.refreshToken());
    HttpRequest request = buildTokenRequest(accountsUrl, clientId, clientSecret, body);

    return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        .thenCompose(
            response -> {
              if (response.statusCode() != 200) {
                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Spotify session expired for player. Run /music spotify login again."));
              }
              UserSession updated =
                  SpotifyJson.parseTokenResponse(response.body(), session.refreshToken());
              if (!hasText(updated.accessToken())) {
                return CompletableFuture.failedFuture(
                    new IllegalStateException(
                        "Refreshed Spotify response contained no access_token."));
              }
              saveUserSession(playerUuid, updated);
              return CompletableFuture.completedFuture(updated.accessToken());
            });
  }
}
