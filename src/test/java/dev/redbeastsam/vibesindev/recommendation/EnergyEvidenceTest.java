package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.cache.TrackCache.TrackFeatures;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EnergyEvidenceTest {
  private static Track song(String id, String artist) {
    return new Track(id, "Title " + id, artist, 180, "url");
  }

  private static TrackFeatures energy(double level) {
    return new TrackFeatures(null, null, null, level, 0L);
  }

  @Test
  void conflictingRecordingsDoNotInventAMiddleLevel() {
    var evidence = new EnergyEvidence(energy(0.5));
    evidence.observe(song("a", "Artist"), energy(0.2), List.of(), false);
    evidence.observe(song("b", "Artist"), energy(0.8), List.of(), false);
    var estimate = evidence.estimate(song("new", "Artist & Guest"), List.of(), false, null);
    assertEquals("artist", estimate.source());
    assertEquals(0, estimate.match());
    assertTrue(estimate.adjustment(0.08) < 0);
    assertEquals(0, estimate.adjustment(0), 1e-12);
  }

  @Test
  void weakerLinksHaveLessInfluenceAndNoLinkIsNeutral() {
    var evidence = new EnergyEvidence(energy(0.5));
    evidence.observe(song("a", "Nearby"), energy(0.51), List.of(), false);
    var profile = mock(PlayerTasteProfile.class);
    when(profile.getConnectedArtistsWithStrengths("New")).thenReturn(Map.of("nearby", 0.6));
    var related = evidence.estimate(song("b", "New"), List.of(), false, profile);
    var direct = evidence.estimate(song("c", "Nearby"), List.of(), false, profile);
    assertEquals("related", related.source());
    assertTrue(related.adjustment(0.1) > 0);
    assertTrue(related.confidence() < direct.confidence());
    assertNull(evidence.estimate(song("d", "Different"), List.of(), false, profile));
  }

  @Test
  void genreAndRadioRequireDistinctMeasurementsAndStayScoped() {
    var evidence = new EnergyEvidence(energy(0.4));
    var tags = List.of("Dream pop", "dream pop");
    Track fresh = song("new", "New");
    evidence.observe(song("a", "A"), energy(0.41), tags, true);
    evidence.observe(song("a", "A"), energy(0.41), tags, true);
    evidence.observe(song("b", "B"), energy(Double.NaN), tags, true);
    assertNull(evidence.estimate(fresh, tags, true, null));
    evidence.observe(song("c", "C"), energy(0.43), tags, true);
    assertEquals("genre", evidence.estimate(fresh, List.of("dream pop"), true, null).source());
    evidence.observe(song("d", "D"), energy(0.41), List.of(), false);
    evidence.observe(song("e", "E"), energy(0.41), List.of(), true);
    assertNull(evidence.estimate(fresh, List.of(), true, null));
    evidence.observe(song("f", "F"), energy(0.41), List.of(), true);
    assertEquals("radio", evidence.estimate(fresh, List.of(), true, null).source());
    assertNull(evidence.estimate(fresh, List.of(), false, null));
  }

  @Test
  void matchingTempoCannotHideAJumpBackToThePreviousEnergy() {
    var loud = new TrackFeatures(null, 5.0, 120.0, 0.85, 0.45, 0);
    var quiet = new TrackFeatures(null, 5.0, 120.0, 0.55, 0.45, 0);
    var transition = AudioTransition.compare(List.of("now", "prior", "older"),
        Map.of("now", quiet, "prior", loud, "older", loud), loud);
    double score = transition.adjustment(0.08, 0.10, 0.06, transition.activityMatch());
    assertTrue(score - AudioTransition.jumpPenalty(quiet, loud, 0.08) < 0);
    assertEquals(0, AudioTransition.jumpPenalty(loud, null, 0.08));
    assertEquals(0, AudioTransition.jumpPenalty(quiet, loud, 0));
    assertEquals(0, AudioTransition.jumpPenalty(quiet, energy(0.6), 0.08));
  }

  @Test
  void jumpRiskDistinguishesModerateMismatchesFromLargeJumps() {
    var e = new EnergyEvidence(energy(0.5));
    e.observe(song("a", "Medium"), energy(0.65), List.of(), false);
    e.observe(song("b", "Far"), energy(0.90), List.of(), false);
    var medium = e.estimate(song("c", "Medium"), List.of(), false, null);
    var far = e.estimate(song("d", "Far"), List.of(), false, null);
    assertEquals(medium.match(), far.match(), 1e-9);
    assertTrue(medium.jumpRisk() < far.jumpRisk());
    assertTrue(medium.adjustment(0.08) > far.adjustment(0.08));
    assertEquals(0, AudioTransition.jumpRisk(null, energy(0.5)));
  }

  @Test
  void splitExamplesReduceConfidenceAndInvalidSamplesDoNotConsumeAnId() {
    var e = new EnergyEvidence(energy(0.5));
    e.observe(song("a", "Split"), energy(Double.NaN), List.of(), false);
    e.observe(song("a", "Split"), energy(0.50), List.of(), false);
    e.observe(song("b", "Split"), energy(0.95), List.of(), false);
    e.observe(song("c", "Steady"), energy(0.50), List.of(), false);
    e.observe(song("d", "Steady"), energy(0.50), List.of(), false);
    var split = e.estimate(song("x", "Split"), List.of(), false, null);
    var steady = e.estimate(song("y", "Steady"), List.of(), false, null);
    assertEquals(0.5, split.match(), 1e-9);
    assertEquals(0.5, split.jumpRisk(), 1e-9);
    assertTrue(split.confidence() < steady.confidence());
  }

  @Test
  void recentCompletionsGiveAnUnseenArtistEvidenceWithoutUsingTheWholeCatalog() {
    var fresh = song("new", "New");
    var safe = new EnergyEvidence(energy(0.51));
    var risky = new EnergyEvidence(energy(0.91));
    for (int i = 0; i < 4; i++) {
      assertNull(safe.estimate(fresh, List.of(), false, null));
      Track t = song("t" + i, "Artist" + i);
      safe.observeCompletion(t, energy(0.5), List.of());
      risky.observeCompletion(t, energy(0.5), List.of());
    }
    var predicted = safe.estimate(fresh, List.of(), false, null);
    assertEquals("session", predicted.source());
    assertTrue(predicted.adjustment(0.08) > 0);
    assertTrue(risky.estimate(fresh, List.of(), false, null).adjustment(0.08) < 0);
    assertNull(new EnergyEvidence(energy(0.5)).estimate(fresh, List.of(), false, null));
  }

  @Test
  void weakGraphLinksCannotReplaceConsistentGenreEvidence() {
    var e = new EnergyEvidence(energy(0.5));
    var profile = new PlayerTasteProfile(java.util.UUID.randomUUID());
    var fresh = song("new", "Newcomer");
    profile.registerLineage("Newcomer", "Loud", 0.1);
    e.observe(song("a", "Loud"), energy(0.85), List.of(), false);
    assertNull(e.estimate(fresh, List.of(), false, profile));
    profile.registerLineage("Newcomer", "Loud", 0.85);
    var tags = List.of("mellow");
    e.observe(song("b", "Second"), energy(0.51), tags, false);
    e.observe(song("c", "Third"), energy(0.49), tags, false);
    var estimate = e.estimate(fresh, tags, false, profile);
    assertEquals("genre", estimate.source());
    assertTrue(estimate.adjustment(0.08) > 0);
  }
}
