package dev.redbeastsam.vibesindev.spotify;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient.SpotifyArtistSummary;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient.UserSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class SpotifyJson {
  record PageMeta(int rawItemsCount, int limit, int total, boolean hasExplicitNextNull) {}

  private SpotifyJson() {}

  static String enc(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  static JsonObject parseObject(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      JsonElement root = JsonParser.parseString(json);
      return root != null && root.isJsonObject() ? root.getAsJsonObject() : null;
    } catch (Exception ignored) {
      return null;
    }
  }

  static String str(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) {
      return null;
    }
    JsonElement el = obj.get(key);
    return el != null && el.isJsonPrimitive() && !el.isJsonNull() ? el.getAsString() : null;
  }

  static String strOr(JsonObject obj, String key, String fallback) {
    String val = str(obj, key);
    return val != null ? val : fallback;
  }

  static long numLong(JsonObject obj, String key, long fallback) {
    if (obj == null || !obj.has(key)) {
      return fallback;
    }
    JsonElement el = obj.get(key);
    if (el != null && el.isJsonPrimitive() && !el.isJsonNull()) {
      try {
        return Math.round(el.getAsDouble());
      } catch (Exception ignored) {
      }
    }
    return fallback;
  }

  static JsonArray objArray(JsonObject obj, String key) {
    return obj != null && obj.has(key) && obj.get(key).isJsonArray()
        ? obj.getAsJsonArray(key)
        : null;
  }

  static JsonObject objChild(JsonObject obj, String key) {
    return obj != null && obj.has(key) && obj.get(key).isJsonObject()
        ? obj.getAsJsonObject(key)
        : null;
  }

  static Track parseTrack(JsonObject tr) {
    if (tr == null) return null;
    String id = strOr(tr, "id", UUID.randomUUID().toString());
    String title = strOr(tr, "name", "Unknown Title");
    long dur = numLong(tr, "duration_ms", 0L) / 1000L;
    String artist = extractArtists(tr, true, "Unknown");

    JsonObject ext = objChild(tr, "external_urls");
    String sourceUrl =
        strOr(ext, "spotify", "spotify-lazy:" + artist + " - " + title + "::" + dur);
    return new Track(id, title, artist, dur, sourceUrl);
  }

  static List<SpotifyTrack> parseAlbumItems(String json) {
    return parseItems(json, false);
  }

  static List<SpotifyTrack> parsePlaylistItems(String json) {
    return parseItems(json, true);
  }

  private static List<SpotifyTrack> parseItems(String json, boolean wrappedInTrack) {
    List<SpotifyTrack> result = new ArrayList<>();
    JsonArray items = objArray(parseObject(json), "items");
    if (items == null) {
      return result;
    }
    for (JsonElement el : items) {
      if (el != null && el.isJsonObject()) {
        JsonObject obj = el.getAsJsonObject();
        SpotifyTrack parsed = parseSpotifyTrack(wrappedInTrack ? objChild(obj, "track") : obj);
        if (parsed != null) {
          result.add(parsed);
        }
      }
    }
    return result;
  }

  static List<Track> parseTrackList(JsonArray items, boolean wrappedInTrack) {
    List<Track> tracks = new ArrayList<>();
    if (items == null) {
      return tracks;
    }
    for (JsonElement el : items) {
      if (el != null && el.isJsonObject()) {
        JsonObject obj = el.getAsJsonObject();
        Track parsed = parseTrack(wrappedInTrack ? objChild(obj, "track") : obj);
        if (parsed != null) {
          tracks.add(parsed);
        }
      }
    }
    return tracks;
  }

  static List<SpotifyArtistSummary> parseArtistSummaries(
      String json, String arrayKey, boolean registerKnown) {
    List<SpotifyArtistSummary> list = new ArrayList<>();
    JsonArray items = objArray(parseObject(json), arrayKey);
    if (items == null) {
      return list;
    }
    for (JsonElement el : items) {
      if (el == null || !el.isJsonObject()) continue;
      JsonObject obj = el.getAsJsonObject();
      String id = strOr(obj, "id", "");
      String name = strOr(obj, "name", "");
      if (name.isBlank()) continue;
      List<String> genres = new ArrayList<>();
      JsonArray genreArr = objArray(obj, "genres");
      if (genreArr != null) {
        for (JsonElement g : genreArr) {
          if (g != null && !g.isJsonNull()) genres.add(g.getAsString());
        }
      }
      list.add(new SpotifyArtistSummary(id, name, genres));
      if (registerKnown && !id.isBlank()) {
        SpotifyClient.registerKnownArtist(name, id);
      }
    }
    return list;
  }

  static PageMeta parsePageMeta(String json, int defaultLimit) {
    JsonObject root = parseObject(json);
    if (root == null) {
      return new PageMeta(0, defaultLimit, 0, true);
    }
    JsonArray items = objArray(root, "items");
    int rawItemsCount = items != null ? items.size() : 0;
    int limit =
        (int) numLong(root, "limit", rawItemsCount > 0 ? rawItemsCount : defaultLimit);
    int total = (int) numLong(root, "total", rawItemsCount);
    boolean hasExplicitNextNull = root.has("next") && root.get("next").isJsonNull();
    return new PageMeta(rawItemsCount, Math.max(1, limit), total, hasExplicitNextNull);
  }

  static UserSession parseTokenResponse(String json, String fallbackRefresh) {
    JsonObject obj = parseObject(json);
    String access = str(obj, "access_token");
    String refresh = str(obj, "refresh_token");
    if (refresh == null || refresh.isBlank()) {
      refresh = fallbackRefresh;
    }
    long expiresIn = numLong(obj, "expires_in", 3600L);
    long expiresAt = System.currentTimeMillis() + Math.max(60L, expiresIn - 60L) * 1000L;
    return new UserSession(access, refresh, expiresAt);
  }

  private static SpotifyTrack parseSpotifyTrack(JsonObject track) {
    if (track == null) return null;
    String id = str(track, "id");
    String title = str(track, "name");
    if (id == null || id.isBlank() || title == null || title.isBlank()) {
      return null;
    }
    long durationSec = numLong(track, "duration_ms", 0L) / 1000L;
    return new SpotifyTrack(id, title, extractArtists(track, false, "Unknown"), durationSec);
  }

  static String extractArtists(JsonObject track, boolean registerKnown, String fallback) {
    JsonArray arr = objArray(track, "artists");
    if (arr == null) {
      return fallback;
    }
    List<String> artistNames = new ArrayList<>();
    for (JsonElement aEl : arr) {
      if (aEl != null && aEl.isJsonObject()) {
        JsonObject aObj = aEl.getAsJsonObject();
        String aName = str(aObj, "name");
        if (aName != null && !aName.isBlank()) {
          artistNames.add(aName);
          if (registerKnown) {
            String aId = str(aObj, "id");
            if (aId != null) {
              SpotifyClient.registerKnownArtist(aName, aId);
            }
          }
        }
      }
    }
    return artistNames.isEmpty() ? fallback : String.join(", ", artistNames);
  }

  static String extractId(String input, String marker) {
    if (input == null || marker == null) {
      return null;
    }
    int index = input.indexOf(marker);
    if (index < 0) {
      if (marker.startsWith("/") && marker.endsWith("/")) {
        String altMarker = ":" + marker.substring(1);
        index = input.indexOf(altMarker);
        if (index < 0) return null;
        marker = altMarker;
      } else {
        return null;
      }
    }

    String rest = input.substring(index + marker.length());
    int end = rest.length();
    for (int i = 0; i < rest.length(); i++) {
      char c = rest.charAt(i);
      if (c == '?' || c == '&' || c == '/' || c == '#' || Character.isWhitespace(c)) {
        end = i;
        break;
      }
    }
    String id = rest.substring(0, end);
    return id.isBlank() ? null : id;
  }
}
