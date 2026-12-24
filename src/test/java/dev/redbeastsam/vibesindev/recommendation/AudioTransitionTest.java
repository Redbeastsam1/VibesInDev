package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;

import dev.redbeastsam.vibesindev.cache.TrackCache.TrackFeatures;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AudioTransitionTest {
  @Test
  void tempoIsSymmetricAndRecognizesHalfTime() {
    assertEquals(1, AudioTransition.tempoSimilarity(90.0, 90.0));
    assertEquals(AudioTransition.tempoSimilarity(120.0, 95.0),
        AudioTransition.tempoSimilarity(95.0, 120.0), 1e-9);
    assertTrue(AudioTransition.tempoSimilarity(85.0, 170.0)
        > AudioTransition.tempoSimilarity(85.0, 120.0));
    assertNull(AudioTransition.tempoSimilarity(null, 80.0));
    assertNull(AudioTransition.tempoSimilarity(Double.NaN, 80.0));
    assertNull(AudioTransition.tempoSimilarity(100.0, 0.0));
  }

  @Test
  void missingFeaturesAreNeutralAndWeightsAreIndependent() {
    var reference = new TrackFeatures(null, null, 110.0, 0.3, 0);
    var fast = new TrackFeatures(null, null, 155.0, 0.3, 0);
    var map = Map.of("now", reference);
    var mixed = AudioTransition.compare(List.of("now"), map, fast);
    assertTrue(mixed.adjustment(0, 0.1, 0, null) < 0);
    assertTrue(mixed.adjustment(0.1, 0, 0, null) > 0);
    assertEquals(0, mixed.adjustment(0, 0, 0, null));
    assertEquals(0, AudioTransition.compare(List.of("now"), map, null).adjustment(0.1, 0.1, 0, null));
    assertEquals(0, AudioTransition.compare(List.of("missing"), map, fast).adjustment(0.1, 0.1, 0, null));
    var priorOnly = AudioTransition.compare(List.of("missing", "now"), map, reference);
    assertTrue(priorOnly.tempoMatch() > 0.5 && priorOnly.tempoMatch() < 1);
  }

  @Test
  void historyDoesNotCountTheSeedTwiceAndResetsOnManualPlay() {
    var session = new SessionContext();
    Track current = null;
    for (int i = 0; i < 5; i++) {
      current = new Track("id" + i, "Song " + i, "Artist", 200, "");
      if (i == 4) assertEquals(List.of("id4", "id3", "id2"), session.transitionHistory(current).ids(false));
      session.recordCompletedTrack(current, List.of(), 0, null);
    }
    assertEquals(List.of("id4", "id3", "id2"), session.transitionHistory(current).ids(false));
    assertEquals(5, session.transitionHistory(current).ids(true).size());
    session.startStation(current);
    assertEquals(List.of("id4"), session.transitionHistory(current).ids(false));
  }

  @Test
  void activityAndEnergyCatchLargeJumpsEvenWithIdenticalTempo() {
    var reference = new TrackFeatures(null, null, 100.0, 0.50, 0.30, 0);
    var close = new TrackFeatures(null, null, 100.0, 0.52, 0.31, 0);
    var jump = new TrackFeatures(null, null, 100.0, 0.69, 0.48, 0);
    var unknown = new TrackFeatures(null, null, 100.0, null, Double.NaN, 0);
    var map = Map.of("now", reference);
    var window = List.of("now");
    var smooth = AudioTransition.compare(window, map, close);
    var harsh = AudioTransition.compare(window, map, jump);
    assertEquals(1, smooth.energyMatch());
    assertEquals(1, smooth.activityMatch());
    assertTrue(harsh.adjustment(0.08, 0.08, 0.07, harsh.activityMatch()) < 0);
    assertNull(AudioTransition.compare(window, map, unknown).activityMatch());
    assertFalse(AudioTransition.comparable(reference, unknown, 0.1, 0, 0.1));
    assertFalse(AudioTransition.comparable(reference, close, 0, 0, 0));
  }

  @Test
  void explicitMoodCuesHelpUnmeasuredDiscoveriesWithoutGuessingFromSongNames() {
    Mood quiet = Mood.from("Track (Acoustic)", List.of("club"));
    Mood chill = Mood.from("Track", List.of("chill pop"));
    Mood intense = Mood.from("Track", List.of("hardstyle"));
    Mood ambiguous = Mood.from("Happy", List.of("ambient", "hardcore"));
    assertTrue(quiet.match(chill, null) > 0.5);
    assertTrue(quiet.match(intense, null) < 0.5);
    assertNull(chill.match(ambiguous, null));
    assertEquals(0.8, chill.match(ambiguous, 0.8));
    Mood sad = Mood.from("Track (Sad Version)", List.of());
    assertNull(sad.match(ambiguous, null));
    assertTrue(sad.match(Mood.from("Track", List.of("melancholic")), null)
        > sad.match(Mood.from("Track", List.of("uplifting")), null));
  }

  @Test
  void aReturnToTheStationShouldBeGradualAndRequireMeasurements() {
    var root = new TrackFeatures(null, null, null, 0.40, 0);
    var now = new TrackFeatures(null, null, null, 0.53, 0);
    var closer = new TrackFeatures(null, null, null, 0.47, 0);
    var farther = new TrackFeatures(null, null, null, 0.59, 0);
    var invalid = new TrackFeatures(null, null, null, Double.NaN, 0);
    assertTrue(AudioTransition.stationAdjustment(root, now, closer, 0.08) > 0);
    assertTrue(AudioTransition.stationAdjustment(root, now, farther, 0.08) < 0);
    assertTrue(AudioTransition.stationAdjustment(root, farther, root, 0.08) <= 0);
    assertEquals(0, AudioTransition.stationAdjustment(null, now, closer, 0.08));
    assertEquals(0, AudioTransition.stationAdjustment(root, invalid, closer, 0.08));
    assertEquals(0, AudioTransition.stationAdjustment(root, now, null, 0.08));
    assertEquals(0, AudioTransition.stationAdjustment(root, now, closer, 0));
  }
}
