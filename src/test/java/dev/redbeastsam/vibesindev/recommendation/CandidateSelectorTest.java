package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;

import dev.redbeastsam.vibesindev.model.Track;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

@SuppressWarnings("null")
public class CandidateSelectorTest {
  @Test
  void artistVarietySurvivesShortlistingEvenWithManyDifferentSongsByOneArtist() {
    List<RecommendationCandidate> candidates = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      candidates.add(new RecommendationCandidate(
          new Track("id" + i, "Song " + i, "Popular", 200, "url"),
          0.90, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false));
    }
    assertEquals(8, CandidateSelector.greedyMmr(candidates, List.of(), Map.of(), 0.7, 8).size());
    candidates.add(new RecommendationCandidate(
        new Track("new", "New Song", "Different", 200, "url"),
        0.85, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false));
    var picks = CandidateSelector.greedyMmr(candidates, List.of(), Map.of(), 0.7, 8);
    assertEquals("new", picks.get(1).candidate().track().id());
    assertEquals("id1", CandidateSelector.greedyMmr(candidates, List.of(), Map.of(), 1, 8)
        .get(1).candidate().track().id());
  }

  @Test
  void duplicateUploadsDoNotDisplaceOtherSongs() {
    List<RecommendationCandidate> candidates = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      candidates.add(new RecommendationCandidate(
          new Track("upload" + i, "Song (Official Video)", "Artist", 200, "url"),
          1.0 - i * 0.01, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false));
    }
    candidates.add(new RecommendationCandidate(
        new Track("different", "Another Song", "Other Artist", 200, "url"),
        0.5, RecommendationCandidate.Source.YOUTUBE_RADIO, "", false));
    var picks = CandidateSelector.greedyMmr(candidates, List.of(), Map.of(), 0.7, 8);
    assertEquals(2, picks.size());
    assertEquals("upload0", picks.get(0).candidate().track().id());
    assertEquals("different", picks.get(1).candidate().track().id());
  }

  @Test
  public void testSimilarityMetric() {
    Track a = new Track("1", "Blinding Lights", "The Weeknd", 200, "url");
    Track bSameArtist = new Track("2", "Starboy", "The Weeknd", 230, "url");
    Track cCover = new Track("3", "Blinding Lights (Live)", "Another Artist", 210, "url");
    Track dDifferent = new Track("4", "Levitating", "Dua Lipa", 200, "url");

    Map<String, List<String>> genres =
        Map.of(
            "the weeknd", List.of("pop", "r&b"),
            "dua lipa", List.of("pop", "dance"));

    // Same artist -> 1.0
    assertEquals(1.0, CandidateSelector.similarity(a, bSameArtist, genres), 1e-6);

    // Same composition title (live/cover) -> 0.9
    assertEquals(0.9, CandidateSelector.similarity(a, cCover, genres), 1e-6);

    // Pop genre overlap (intersection: "pop" (1), union: "pop", "r&b", "dance" (3)) -> Jaccard =
    // 1/3 * 0.6 = 0.2
    assertEquals(0.2, CandidateSelector.similarity(a, dDifferent, genres), 1e-6);
  }

  @Test
  public void testGreedyMmrDiversifiesCandidates() {
    // Create 5 songs by the SAME artist (high score) and 5 songs by DIFFERENT artists (slightly
    // lower score)
    List<RecommendationCandidate> candidates = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      Track t = new Track("same_" + i, "Song " + i, "Same Artist", 200, "url");
      candidates.add(
          new RecommendationCandidate(
              t, 0.90 - (i * 0.01), RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false));
    }
    for (int i = 0; i < 5; i++) {
      Track t = new Track("diff_" + i, "Track " + i, "Diverse Artist " + i, 200, "url");
      candidates.add(
          new RecommendationCandidate(
              t, 0.82 - (i * 0.01), RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false));
    }

    // Run MMR to select 6 items
    List<CandidateSelector.MmrCandidate> selected =
        CandidateSelector.greedyMmr(
            candidates, Collections.emptyList(), Collections.emptyMap(), 0.70, 6);

    assertEquals(6, selected.size());

    // First item should be the highest-scoring candidate from "Same Artist"
    assertEquals("same_0", selected.get(0).candidate().track().id());

    // Subsequent items should NOT all be from "Same Artist" because MMR penalizes maxSim = 1.0!
    long diverseCount =
        selected.stream()
            .filter(m -> m.candidate().track().artist().startsWith("Diverse Artist"))
            .count();
    assertTrue(
        diverseCount >= 2,
        "MMR must interleave diverse artists instead of packing only the same artist");
  }

  @Test
  public void testTemperatureZeroReturnsArgmax() {
    RecommendationCandidate c1 =
        new RecommendationCandidate(
            new Track("1", "T1", "A1", 200, "u"),
            0.8,
            RecommendationCandidate.Source.YOUTUBE_RADIO,
            "",
            false);
    RecommendationCandidate c2 =
        new RecommendationCandidate(
            new Track("2", "T2", "A2", 200, "u"),
            0.95,
            RecommendationCandidate.Source.YOUTUBE_RADIO,
            "",
            false);
    RecommendationCandidate c3 =
        new RecommendationCandidate(
            new Track("3", "T3", "A3", 200, "u"),
            0.7,
            RecommendationCandidate.Source.YOUTUBE_RADIO,
            "",
            false);

    List<CandidateSelector.MmrCandidate> mmrList =
        List.of(
            new CandidateSelector.MmrCandidate(c1, 0.8),
            new CandidateSelector.MmrCandidate(c2, 0.95),
            new CandidateSelector.MmrCandidate(c3, 0.7));

    Random rng = new Random(42);
    RecommendationCandidate chosen = CandidateSelector.softmaxSample(mmrList, 0.0, rng);
    assertNotNull(chosen);
    assertEquals("2", chosen.track().id(), "Temperature 0 must return argmax (highest MMR score)");
  }

  @Test
  public void testSoftmaxDistributionOver10000Samples() {
    RecommendationCandidate cHigh =
        new RecommendationCandidate(
            new Track("high", "T1", "A1", 200, "u"),
            0.95,
            RecommendationCandidate.Source.YOUTUBE_RADIO,
            "",
            false);
    RecommendationCandidate cLow =
        new RecommendationCandidate(
            new Track("low", "T2", "A2", 200, "u"),
            0.80,
            RecommendationCandidate.Source.YOUTUBE_RADIO,
            "",
            false);

    List<CandidateSelector.MmrCandidate> mmrList =
        List.of(
            new CandidateSelector.MmrCandidate(cHigh, 0.95),
            new CandidateSelector.MmrCandidate(cLow, 0.80));

    Random rng = new Random(42);
    int highCount = 0;
    int lowCount = 0;
    int trials = 10_000;

    for (int i = 0; i < trials; i++) {
      RecommendationCandidate chosen = CandidateSelector.softmaxSample(mmrList, 0.08, rng);
      if (chosen.track().id().equals("high")) {
        highCount++;
      } else {
        lowCount++;
      }
    }

    // With delta = 0.15 and temperature = 0.08, exp(0.15/0.08) = exp(1.875) ≈ 6.52
    // High count should be roughly ~86% of trials, but low count must also be non-zero
    assertTrue(highCount > 7000, "High scoring track should be chosen most of the time (>70%)");
    assertTrue(
        lowCount > 500,
        "Lower scoring track should still be chosen occasionally for diversity (>5%)");
  }

  @Test
  void varietySharesCloseChoicesAndPreservesDistantPenaltiesAndGreedyMode() {
    List<CandidateSelector.MmrCandidate> pool = new ArrayList<>();
    for (double score : new double[] {0.9, 0.885, 0.87, 0.5}) {
      var id = "id" + score;
      var candidate = new RecommendationCandidate(new Track(id, id, id, 180, "url"),
          score, RecommendationCandidate.Source.DISCOVERY, "", false);
      pool.add(new CandidateSelector.MmrCandidate(candidate, score));
    }
    var spread = CandidateSelector.spreadCloseScores(pool, 0.08);
    var before = CandidateSelector.computeSoftmaxProbabilities(pool, 0.08);
    var after = CandidateSelector.computeSoftmaxProbabilities(spread, 0.08);
    assertTrue(after[0] < before[0]);
    assertTrue(after[2] > before[2]);
    assertTrue(after[3] <= before[3]);
    assertTrue(after[0] > after[1] && after[1] > after[2]);
    assertSame(pool, CandidateSelector.spreadCloseScores(pool, 0));
    assertSame(pool, CandidateSelector.spreadCloseScores(pool, 0.01));
  }

  @Test
  void widerSpacingOnlyAppliesWhenManyArtistsAreAvailable() {
    PlayerTasteProfile profile = new PlayerTasteProfile(java.util.UUID.randomUUID());
    List<RecommendationCandidate> pool = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      var track = new Track("id" + i, "Song " + i, "Artist " + i, 180, "url");
      profile.recordStart(track);
      pool.add(new RecommendationCandidate(track, 0.8, RecommendationCandidate.Source.DISCOVERY,
          "", false));
    }
    var wide = RecommendationEngine.recentArtistWindow(profile, pool, true);
    assertEquals(12, wide.size());
    assertEquals("id15", wide.getLast().id());
    assertEquals(5, RecommendationEngine.recentArtistWindow(profile, pool, false).size());
    assertEquals(5, RecommendationEngine.recentArtistWindow(profile, pool.subList(0, 4), true).size());
    // The last 12 plays cover artists 4 through 15. Retain the longer window only
    // if enough previously unheard choices remain in a narrower shortlist.
    assertEquals(12, RecommendationEngine.recentArtistWindow(profile, pool.subList(0, 7), true).size());
    assertEquals(5, RecommendationEngine.recentArtistWindow(profile, pool.subList(6, 13), true).size());
  }

  @Test
  void sparsePoolDistinguishesAnUnplayedAlternativeFromAnArtistJustHeard() {
    var first = new Track("first", "First song", "Common", 180, "url");
    var second = new Track("second", "Different tune", "Common", 180, "url");
    var pool = List.of(
        new RecommendationCandidate(first, 0.9, RecommendationCandidate.Source.DISCOVERY, "", false),
        new RecommendationCandidate(second, 0.8, RecommendationCandidate.Source.DISCOVERY, "", false));
    var alternatives = CandidateSelector.greedyMmr(pool, List.of(), Map.of(), 0.7, 12, true);
    var recent = CandidateSelector.greedyMmr(pool, List.of(first), Map.of(), 0.7, 12, true);
    var fixed = CandidateSelector.greedyMmr(pool, List.of(), Map.of(), 0.7, 12, false);
    assertTrue(alternatives.getLast().mmrScore() > fixed.getLast().mmrScore());
    assertEquals(fixed.getLast().mmrScore(), recent.getLast().mmrScore());
  }

  @Test
  void stationBalancePreservesUnmeasuredProbabilitiesAndHandlesTinyTemperature() {
    var picks = new ArrayList<CandidateSelector.MmrCandidate>();
    for (int i = 0; i < 4; i++) {
      var t = new Track("s" + i, "Track", "Artist " + i, 200, "");
      var candidate = new RecommendationCandidate(t, 0.5,
          RecommendationCandidate.Source.DISCOVERY, "", false);
      picks.add(new CandidateSelector.MmrCandidate(candidate, 0.5 - 0.01 * i));
    }
    var shifts = Map.of("s0", -0.15, "s2", 0.05);
    assertSame(picks, CandidateSelector.balanceStationEnergy(picks, Map.of("s2", 0.05), 0.08));
    for (double temp : List.of(0.08, 0.01, 1e-10, 0.0)) {
      var balanced = CandidateSelector.balanceStationEnergy(picks, shifts, temp);
      var before = CandidateSelector.computeSoftmaxProbabilities(picks, temp);
      var after = CandidateSelector.computeSoftmaxProbabilities(balanced, temp);
      assertEquals(before[1], after[1], 1e-12);
      assertEquals(before[3], after[3], 1e-12);
      assertTrue(after[2] > after[0]);
      assertEquals(1.0, java.util.Arrays.stream(after).sum(), 1e-12);
    }
  }
}
