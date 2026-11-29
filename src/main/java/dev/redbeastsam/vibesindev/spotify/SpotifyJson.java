package dev.redbeastsam.vibesindev.spotify;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.redbeastsam.vibesindev.model.Track;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class SpotifyJson {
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

    com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();

    if (!obj.has("items") || !obj.get("items").isJsonArray()) {
      return result;
    }

    com.google.gson.JsonArray items = obj.getAsJsonArray("items");

    for (com.google.gson.JsonElement el : items) {
      if (!el.isJsonObject()) continue;

      com.google.gson.JsonObject track = el.getAsJsonObject();

      String title =
          track.has("name") && !track.get("name").isJsonNull()
              ? track.get("name").getAsString()
              : null;

      String id =
          track.has("id") && !track.get("id").isJsonNull() ? track.get("id").getAsString() : null;

      long durationMs =
          track.has("duration_ms") && !track.get("duration_ms").isJsonNull()
              ? track.get("duration_ms").getAsLong()
              : 0;

      String artist = "Unknown";

      if (track.has("artists")
          && track.get("artists").isJsonArray()
          && track.getAsJsonArray("artists").size() > 0) {
        com.google.gson.JsonObject firstArtist =
            track.getAsJsonArray("artists").get(0).getAsJsonObject();

        if (firstArtist.has("name") && !firstArtist.get("name").isJsonNull()) {
          artist = firstArtist.get("name").getAsString();
        }
      }

      if (id != null && title != null && !id.isBlank()) {
        result.add(new SpotifyTrack(id, title, artist, durationMs / 1000));
      }
    }

    return result;
  }

  static List<SpotifyTrack> parsePlaylistItems(String json) {
    List<SpotifyTrack> result = new ArrayList<>();

    try {
      com.google.gson.JsonObject root =
          com.google.gson.JsonParser.parseString(json).getAsJsonObject();

      com.google.gson.JsonArray items =
          root.has("items") && root.get("items").isJsonArray()
              ? root.getAsJsonArray("items")
              : null;

      if (items == null) return result;

      for (com.google.gson.JsonElement el : items) {
        if (!el.isJsonObject()) continue;

        com.google.gson.JsonObject item = el.getAsJsonObject();

        // Each playlist item wraps the actual track in a "track" field

        if (!item.has("track") || item.get("track").isJsonNull()) continue;

        com.google.gson.JsonObject track = item.getAsJsonObject("track");

        // Skip local files (no Spotify ID)

        if (!track.has("id") || track.get("id").isJsonNull()) continue;

        String id = track.get("id").getAsString();

        if (id.isBlank()) continue;

        String title =
            track.has("name") && !track.get("name").isJsonNull()
                ? track.get("name").getAsString()
                : null;

        long durationMs =
            track.has("duration_ms") && !track.get("duration_ms").isJsonNull()
                ? track.get("duration_ms").getAsLong()
                : 0L;

        String artist = "Unknown";

        if (track.has("artists") && track.get("artists").isJsonArray()) {
          com.google.gson.JsonArray artists = track.getAsJsonArray("artists");

          if (!artists.isEmpty() && artists.get(0).isJsonObject()) {
            com.google.gson.JsonObject first = artists.get(0).getAsJsonObject();

            if (first.has("name") && !first.get("name").isJsonNull()) {
              artist = first.get("name").getAsString();
            }
          }
        }

        if (title != null && !title.isBlank()) {
          result.add(new SpotifyTrack(id, title, artist, durationMs / 1000));
        }
      }
    } catch (Exception e) {
      // Malformed JSON — return whatever we collected so far
    }

    return result;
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
