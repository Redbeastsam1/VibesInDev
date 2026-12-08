package dev.redbeastsam.vibesindev.spotify;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.redbeastsam.vibesindev.model.Track;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class SpotifyJson {
  record PageMeta(
      int rawItemsCount,
      int limit,
      int total,
      boolean hasExplicitNextNull,
      boolean hasNextUrl) {}

  private SpotifyJson() {}

  static String enc(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  static Track parseTrack(com.google.gson.JsonObject tr) {
    if (tr == null) return null;
    String id =
        tr.has("id") && !tr.get("id").isJsonNull()
            ? tr.get("id").getAsString()
            : java.util.UUID.randomUUID().toString();
    String title =
        tr.has("name") && !tr.get("name").isJsonNull()
            ? tr.get("name").getAsString()
            : "Unknown Title";

    long dur = 0;
    if (tr.has("duration_ms") && !tr.get("duration_ms").isJsonNull()) {
      dur = tr.get("duration_ms").getAsLong() / 1000L;
    }

    String artist = "Unknown";
    if (tr.has("artists") && tr.get("artists").isJsonArray()) {
      com.google.gson.JsonArray arr = tr.getAsJsonArray("artists");
      java.util.List<String> artistNames = new java.util.ArrayList<>();
      for (com.google.gson.JsonElement aEl : arr) {
        if (aEl != null && aEl.isJsonObject()) {
          com.google.gson.JsonObject aObj = aEl.getAsJsonObject();
          if (aObj.has("name") && !aObj.get("name").isJsonNull()) {
            String aName = aObj.get("name").getAsString();
            artistNames.add(aName);
            if (aObj.has("id") && !aObj.get("id").isJsonNull()) {
              SpotifyClient.registerKnownArtist(aName, aObj.get("id").getAsString());
            }
          }
        }
      }
      if (!artistNames.isEmpty()) {
        artist = String.join(", ", artistNames);
      }
    }

    String sourceUrl = "spotify-lazy:" + artist + " - " + title + "::" + dur;
    if (tr.has("external_urls") && tr.get("external_urls").isJsonObject()) {
      com.google.gson.JsonObject ext = tr.getAsJsonObject("external_urls");
      if (ext.has("spotify") && !ext.get("spotify").isJsonNull()) {
        sourceUrl = ext.get("spotify").getAsString();
      }
    }

    return new dev.redbeastsam.vibesindev.model.Track(id, title, artist, dur, sourceUrl);
  }

  // PER-PLAYER TOKEN & TASTE PROFILE INGESTION

  // =========================================================


  static List<SpotifyTrack> parseAlbumItems(String json) {
    List<SpotifyTrack> result = new ArrayList<>();
    if (json == null || json.isBlank()) {
      return result;
    }

    try {
      JsonElement rootEl = JsonParser.parseString(json);
      if (!rootEl.isJsonObject()) {
        return result;
      }

      JsonObject obj = rootEl.getAsJsonObject();
      if (!obj.has("items") || !obj.get("items").isJsonArray()) {
        return result;
      }

      JsonArray items = obj.getAsJsonArray("items");
      for (JsonElement el : items) {
        if (el == null || !el.isJsonObject()) {
          continue;
        }
        SpotifyTrack parsed = parseSpotifyTrack(el.getAsJsonObject());
        if (parsed != null) {
          result.add(parsed);
        }
      }
    } catch (Exception ignored) {
      // Malformed JSON — return whatever we collected so far
    }

    return result;
  }

  static List<SpotifyTrack> parsePlaylistItems(String json) {
    List<SpotifyTrack> result = new ArrayList<>();
    if (json == null || json.isBlank()) {
      return result;
    }

    try {
      JsonElement rootEl = JsonParser.parseString(json);
      if (!rootEl.isJsonObject()) {
        return result;
      }

      JsonObject root = rootEl.getAsJsonObject();
      JsonArray items =
          root.has("items") && root.get("items").isJsonArray()
              ? root.getAsJsonArray("items")
              : null;

      if (items == null) {
        return result;
      }

      for (JsonElement el : items) {
        if (el == null || !el.isJsonObject()) {
          continue;
        }

        JsonObject item = el.getAsJsonObject();

        // Each playlist item wraps the actual track in a "track" field
        if (!item.has("track") || !item.get("track").isJsonObject()) {
          continue;
        }

        SpotifyTrack parsed = parseSpotifyTrack(item.getAsJsonObject("track"));
        if (parsed != null) {
          result.add(parsed);
        }
      }
    } catch (Exception ignored) {
      // Malformed JSON — return whatever we collected so far
    }

    return result;
  }

  static PageMeta parsePageMeta(String json, int defaultLimit) {
    if (json == null || json.isBlank()) {
      return new PageMeta(0, defaultLimit, 0, true, false);
    }
    try {
      JsonElement rootEl = JsonParser.parseString(json);
      if (!rootEl.isJsonObject()) {
        return new PageMeta(0, defaultLimit, 0, true, false);
      }
      JsonObject root = rootEl.getAsJsonObject();
      int rawItemsCount =
          root.has("items") && root.get("items").isJsonArray()
              ? root.getAsJsonArray("items").size()
              : 0;
      int limit =
          root.has("limit")
                  && root.get("limit").isJsonPrimitive()
                  && !root.get("limit").isJsonNull()
              ? Math.max(1, (int) Math.round(root.get("limit").getAsDouble()))
              : (rawItemsCount > 0 ? rawItemsCount : defaultLimit);
      int total =
          root.has("total")
                  && root.get("total").isJsonPrimitive()
                  && !root.get("total").isJsonNull()
              ? (int) Math.round(root.get("total").getAsDouble())
              : rawItemsCount;
      boolean hasNextField = root.has("next");
      boolean hasExplicitNextNull = hasNextField && root.get("next").isJsonNull();
      boolean hasNextUrl =
          hasNextField
              && root.get("next").isJsonPrimitive()
              && !root.get("next").isJsonNull()
              && !root.get("next").getAsString().isBlank();
      return new PageMeta(rawItemsCount, limit, total, hasExplicitNextNull, hasNextUrl);
    } catch (Exception ignored) {
      return new PageMeta(0, defaultLimit, 0, true, false);
    }
  }

  private static SpotifyTrack parseSpotifyTrack(JsonObject track) {
    if (track == null) {
      return null;
    }

    String id =
        track.has("id") && track.get("id").isJsonPrimitive() && !track.get("id").isJsonNull()
            ? track.get("id").getAsString()
            : null;
    if (id == null || id.isBlank()) {
      return null;
    }

    String title =
        track.has("name")
                && track.get("name").isJsonPrimitive()
                && !track.get("name").isJsonNull()
            ? track.get("name").getAsString()
            : null;
    if (title == null || title.isBlank()) {
      return null;
    }

    long durationMs = 0L;
    if (track.has("duration_ms")
        && track.get("duration_ms").isJsonPrimitive()
        && !track.get("duration_ms").isJsonNull()) {
      try {
        durationMs = track.get("duration_ms").getAsLong();
      } catch (Exception ignored) {
      }
    }

    String artist = extractArtists(track);
    return new SpotifyTrack(id, title, artist, durationMs / 1000L);
  }

  private static String extractArtists(JsonObject track) {
    if (!track.has("artists") || !track.get("artists").isJsonArray()) {
      return "Unknown";
    }

    List<String> artistNames = new ArrayList<>();
    for (JsonElement aEl : track.getAsJsonArray("artists")) {
      if (aEl != null && aEl.isJsonObject()) {
        JsonObject aObj = aEl.getAsJsonObject();
        if (aObj.has("name")
            && aObj.get("name").isJsonPrimitive()
            && !aObj.get("name").isJsonNull()) {
          String aName = aObj.get("name").getAsString();
          if (!aName.isBlank()) {
            artistNames.add(aName);
          }
        }
      }
    }
    return artistNames.isEmpty() ? "Unknown" : String.join(", ", artistNames);
  }

  static String extractId(String input, String marker) {
    if (input == null || marker == null) {
      return null;
    }

    int index = input.indexOf(marker);

    if (index < 0) {
      // Also support Spotify URI syntax (e.g. spotify:track:...)

      if (marker.startsWith("/") && marker.endsWith("/")) {
        String altMarker = ":" + marker.substring(1);

        index = input.indexOf(altMarker);

        if (index >= 0) {
          marker = altMarker;
        } else {
          return null;
        }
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

  static String string(String json, String key) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      JsonElement root = JsonParser.parseString(json);
      if (!root.isJsonObject()) {
        return null;
      }
      JsonObject obj = root.getAsJsonObject();
      if (obj.has(key) && obj.get(key).isJsonPrimitive() && !obj.get(key).isJsonNull()) {
        return obj.get(key).getAsString();
      }
    } catch (Exception ignored) {
      // Malformed JSON
    }
    return null;
  }

  static long numberLong(String json, String key, long fallback) {
    if (json == null || json.isBlank()) {
      return fallback;
    }
    try {
      JsonElement root = JsonParser.parseString(json);
      if (!root.isJsonObject()) {
        return fallback;
      }
      JsonObject obj = root.getAsJsonObject();
      if (obj.has(key) && obj.get(key).isJsonPrimitive() && !obj.get(key).isJsonNull()) {
        return Math.round(obj.get(key).getAsDouble());
      }
    } catch (Exception ignored) {
      // Malformed or non-numeric field
    }
    return fallback;
  }

}
