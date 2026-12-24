package dev.redbeastsam.vibesindev.recommendation;

import dev.redbeastsam.vibesindev.cache.TrackCache.TrackFeatures;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Request-local evidence. Estimates are never written to the audio cache. */
final class EnergyEvidence {
  record Estimate(String source, double match, double confidence, double jumpRisk) {
    double adjustment(double weight) {
      // Give discovery more room when the comparison tracks are close to the current song.
      // A steep jump is more informative than a merely imperfect transition.
      return weight * confidence * (match - 0.5 + (0.25 - jumpRisk));
    }
  }

  private static final class Samples {
    int count;
    double sum;
    double squared;
    double risk;

    void add(double fit, double jump) {
      count++;
      sum += fit;
      squared += fit * fit;
      risk += jump;
    }

    Estimate estimate(String source, double limit) {
      double match = sum / count;
      // Fit is in [0,1], so variance cannot exceed 0.25. A split sample gets less trust.
      double variance = Math.max(0, squared / count - match * match);
      double confidence = limit * count / (count + 1.0) * (1 - 2 * variance);
      return new Estimate(source, match, confidence, risk / count);
    }
  }

  private final TrackFeatures current;
  private final Map<String, Samples> artists = new HashMap<>();
  private final Map<String, Samples> genres = new HashMap<>();
  private final Samples radio = new Samples();
  private final Samples station = new Samples();
  private final Set<String> seen = new HashSet<>();

  EnergyEvidence(TrackFeatures seed) {
    current = seed;
  }

  void observe(Track track, TrackFeatures features, List<String> tags, boolean fromRadio) {
    observe(track, features, tags, fromRadio, false);
  }

  void observeCompletion(Track track, TrackFeatures features, List<String> tags) {
    observe(track, features, tags, false, true);
  }

  private void observe(Track track, TrackFeatures features, List<String> tags,
      boolean fromRadio, boolean completed) {
    if (current == null || features == null || track == null || track.id() == null) return;
    Double fit = AudioTransition.levelMatch(current.energy(), features.energy());
    if (fit == null || !seen.add(track.id())) return;
    double risk = AudioTransition.jumpRisk(current, features);
    if (fromRadio) radio.add(fit, risk);
    if (completed) station.add(fit, risk);
    for (String artist : ArtistNames.tokens(track.artist())) {
      if (!artist.isBlank() && !artist.equals("unknown")) {
        artists.computeIfAbsent(artist, k -> new Samples()).add(fit, risk);
      }
    }
    for (String genre : new HashSet<>(PlayerTasteProfile.cleanGenreList(tags))) {
      genres.computeIfAbsent(genre, k -> new Samples()).add(fit, risk);
    }
  }

  Estimate estimate(Track track, List<String> tags, boolean fromRadio, PlayerTasteProfile profile) {
    Samples direct = strongest(artists, ArtistNames.tokens(track.artist()));
    if (direct != null) return direct.estimate("artist", 0.75);

    Samples style = strongest(genres, PlayerTasteProfile.cleanGenreList(tags));
    if (style != null && style.count >= 2) return style.estimate("genre", 0.5);

    if (profile != null && !artists.isEmpty()) {
      double sum = 0, weight = 0, risk = 0;
      for (var link : profile.getConnectedArtistsWithStrengths(track.artist()).entrySet()) {
        Samples sample = artists.get(link.getKey());
        Double strength = link.getValue();
        if (sample == null || strength == null || !Double.isFinite(strength) || strength < 0.5) continue;
        var neighbor = sample.estimate("related", 1);
        double w = Math.min(1, strength) * neighbor.confidence();
        sum += w * neighbor.match();
        risk += w * neighbor.jumpRisk();
        weight += w;
      }
      if (weight > 0) {
        return new Estimate("related", sum / weight, 0.45 * weight / (weight + 1), risk / weight);
      }
    }
    if (fromRadio && radio.count >= 4) return radio.estimate("radio", 0.65);
    return station.count >= 4 ? station.estimate("session", 0.65) : null;
  }

  private static Samples strongest(Map<String, Samples> samples, Iterable<String> keys) {
    Samples best = null;
    for (String key : keys) {
      Samples candidate = samples.get(key);
      if (candidate != null && (best == null || candidate.count > best.count)) best = candidate;
    }
    return best;
  }
}
