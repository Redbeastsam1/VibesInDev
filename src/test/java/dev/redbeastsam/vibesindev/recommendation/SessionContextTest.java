package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;

import dev.redbeastsam.vibesindev.model.Track;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

public class SessionContextTest {
  @Test
  void skipInfluenceFadesAsListeningContinues() {
    SessionContext context = new SessionContext();
    Track seed = new Track("seed", "Seed", "Artist", 200, "url");
    Track candidate = new Track("candidate", "Song", "Skipped Artist", 200, "url");
    context.recordCompletedTrack(seed, List.of("pop"), 2020, "en");
    double before = context.calculateContinuity(candidate, List.of("pop"), 2020, seed, null, true);
    context.recordEarlySkip(candidate, List.of("pop"));
    double immediately = context.calculateContinuity(candidate, List.of("pop"), 2020, seed, null, true);
    for (int i = 0; i < 8; i++) {
      context.recordCompletedTrack(seed, List.of("pop"), 2020, "en");
    }
    double later = context.calculateContinuity(candidate, List.of("pop"), 2020, seed, null, true);
    assertTrue(immediately < later);
    assertTrue(later < before);
    assertTrue(before - later < (before - immediately) / 4);
  }

  @Test
  @DisplayName("Session centroid changes gradually rather than abruptly as genres shift")
  void testSessionCentroidChangesGradually() {
    SessionContext context = new SessionContext();

    Track t1 = new Track("vid_1", "Song A", "Artist A", 180, "http://a");
    Track t2 = new Track("vid_2", "Song B", "Artist B", 180, "http://b");
    Track t3 = new Track("vid_3", "Song C", "Artist C", 180, "http://c");

    // First 2 tracks are electronic
    context.recordCompletedTrack(t1, List.of("electronic"), 2020, "en");
    context.recordCompletedTrack(t2, List.of("electronic"), 2021, "en");

    Map<String, Double> centroidAfterElectronic = context.getGenreCentroid();
    assertTrue(centroidAfterElectronic.containsKey("electronic"));
    assertEquals(1.0, centroidAfterElectronic.get("electronic"), 0.001);

    // 3rd track is rock (sudden switch)
    context.recordCompletedTrack(t3, List.of("rock"), 2022, "en");

    Map<String, Double> centroidAfterRock = context.getGenreCentroid();
    // The most recent rock has weight 1.0, previous electronic has 0.7 + 0.49 = 1.19
    // Both rock and electronic must be present with smooth, gradual transition
    assertTrue(centroidAfterRock.containsKey("electronic"), "Centroid must retain electronic mass");
    assertTrue(centroidAfterRock.containsKey("rock"), "Centroid must incorporate rock mass");
    assertTrue(
        centroidAfterRock.get("electronic") > 0.60,
        "Electronic mass should decay smoothly, not vanish");
    assertTrue(centroidAfterRock.get("rock") > 0.40, "Rock mass should be present proportionally");
  }

  @Test
  @DisplayName("Continuity calculation does not apply any Unicode script-based penalty")
  void testNoScriptMatchInContinuity() {
    SessionContext context = new SessionContext();
    Track seed = new Track("seed_1", "Tum Hi Ho", "Arijit Singh", 240, "http://seed");
    context.recordCompletedTrack(seed, List.of("bollywood", "pop"), 2013, "hi");

    // Candidate 1: Romanized Hindi title
    Track candRoman = new Track("c_1", "Kesariya", "Arijit Singh", 260, "http://c1");
    // Candidate 2: Devanagari Hindi title
    Track candDevanagari = new Track("c_2", "केसरिया", "Arijit Singh", 260, "http://c2");

    double contRoman =
        context.calculateContinuity(candRoman, List.of("bollywood"), 2022, seed, null, true);
    double contDev =
        context.calculateContinuity(candDevanagari, List.of("bollywood"), 2022, seed, null, true);

    // Neither candidate should be penalized for script mismatch; scores should be identical
    assertEquals(
        contRoman, contDev, 0.001, "Script mismatch must not cause any difference in continuity");
  }

  @Test
  @DisplayName("Continuity pro-rata redistributes weight when era or genre is missing")
  void testContinuityProRataWeightRedistribution() {
    SessionContext context = new SessionContext();
    Track seed = new Track("seed_1", "Original Song", "Known Artist", 200, "http://seed");

    // Candidate with NO genre and NO era
    Track candidate = new Track("cand_1", "Another Song", "Known Artist", 200, "http://cand");
    // Artist agreement = 1.0 (weight 0.25), Radio = 0.0 (weight 0.15). Available weight = 0.40
    // Weighted sum = 0.25 * 1.0 + 0.15 * 0.0 = 0.25
    // Normalized = 0.25 / 0.40 = 0.625
    double continuity = context.calculateContinuity(candidate, null, 0, seed, null, false);
    assertEquals(0.625, continuity, 0.01, "Missing genre and era must be redistributed pro-rata");
  }

  @Test
  @DisplayName("Stream C seed rotation adheres to 70% current seed / 30% previous completed tracks")
  void testStreamCSeedRotation() {
    SessionContext context = new SessionContext();
    Track t1 = new Track("t_1", "Past Song 1", "Artist 1", 200, "http://1");
    Track t2 = new Track("t_2", "Past Song 2", "Artist 2", 200, "http://2");
    Track current = new Track("t_curr", "Current Song", "Artist Curr", 200, "http://curr");

    context.recordCompletedTrack(t1, List.of("pop"), 2018, "en");
    context.recordCompletedTrack(t2, List.of("pop"), 2019, "en");

    // Seed with deterministic random
    // When nextFloat() < 0.70 -> returns currentSeed
    context.setRandom(
        new Random() {
          @Override
          public float nextFloat() {
            return 0.50f; // < 0.70
          }
        });
    assertEquals(current, context.getStreamCSeed(current));

    // When nextFloat() >= 0.70 -> returns one of prior completed tracks
    context.setRandom(
        new Random() {
          @Override
          public float nextFloat() {
            return 0.85f; // >= 0.70
          }

          @Override
          public int nextInt(int bound) {
            return 0;
          }
        });
    Track rotated = context.getStreamCSeed(current);
    assertNotEquals(current, rotated, "Must select prior track when p >= 0.70");
    assertTrue(rotated.equals(t1) || rotated.equals(t2));
  }

  @Test
  @DisplayName("Early skip steers continuity away from skipped artist and genres")
  void testEarlySkipSteersContinuityAwayFromSkippedArtistAndGenres() {
    SessionContext context = new SessionContext();
    Track seed = new Track("seed_1", "Seed Song", "Seed Artist", 200, "http://seed");
    context.recordCompletedTrack(seed, List.of("pop", "synthpop"), 2020, "en");

    Track skippedArtistCandidate =
        new Track("cand_a", "Follow Up", "Skipped Artist", 200, "http://a");
    Track skippedGenreCandidate =
        new Track("cand_g", "Heavy Riff", "Other Artist", 200, "http://g");
    Track unrelatedCandidate =
        new Track("cand_u", "Chill Wave", "Fresh Artist", 200, "http://u");

    double beforeArtist =
        context.calculateContinuity(
            skippedArtistCandidate, List.of("pop", "synthpop"), 2020, seed, null, false);
    double beforeLowBase =
        context.calculateContinuity(
            skippedArtistCandidate, List.of("ambient"), 2020, seed, null, false);
    double beforeGenre =
        context.calculateContinuity(
            skippedGenreCandidate, List.of("pop", "metal", "hard rock"), 2020, seed, null, true);
    double beforeUnrelated =
        context.calculateContinuity(
            unrelatedCandidate, List.of("pop", "synthpop"), 2020, seed, null, false);

    // Record early skip for Skipped Artist + metal/hard rock
    Track skipped = new Track("skip_1", "Noisy Track", "Skipped Artist - Topic", 200, "http://s");
    context.recordEarlySkip(skipped, List.of("metal", "hard rock"));

    double afterArtist =
        context.calculateContinuity(
            skippedArtistCandidate, List.of("pop", "synthpop"), 2020, seed, null, false);
    double afterLowBase =
        context.calculateContinuity(
            skippedArtistCandidate, List.of("ambient"), 2020, seed, null, false);
    double afterGenre =
        context.calculateContinuity(
            skippedGenreCandidate, List.of("pop", "metal", "hard rock"), 2020, seed, null, true);
    double afterUnrelated =
        context.calculateContinuity(
            unrelatedCandidate, List.of("pop", "synthpop"), 2020, seed, null, false);

    assertTrue(
        afterArtist < beforeArtist - 0.15,
        "Continuity should drop noticeably for an early-skipped artist");
    assertTrue(beforeLowBase > 0.0);
    assertEquals(0.0, afterLowBase, 1e-6, "Penalized continuity must clamp at 0.0");
    assertTrue(
        afterGenre < beforeGenre - 0.15,
        "Continuity should drop noticeably for genres overlapping early-skipped tracks");
    assertEquals(
        beforeUnrelated,
        afterUnrelated,
        1e-6,
        "Unrelated artist and genres should not be penalized");
    assertTrue(afterArtist >= 0.0 && afterArtist <= 1.0);
    assertTrue(afterGenre >= 0.0 && afterGenre <= 1.0);
  }

  @Test
  @DisplayName("Early skip history is bounded so old skips eventually expire")
  void testEarlySkipHistoryIsBounded() {
    SessionContext context = new SessionContext();
    Track seed = new Track("seed_1", "Seed", "Seed Artist", 200, "http://seed");
    context.recordCompletedTrack(seed, List.of("indie"), 2021, "en");

    Track oldSkipped = new Track("skip_0", "Old Skip", "Old Skipped Artist", 200, "http://0");
    context.recordEarlySkip(oldSkipped, List.of("dubstep"));

    double penalized =
        context.calculateContinuity(
            new Track("c0", "Other", "Old Skipped Artist", 200, "http://c0"),
            List.of("indie"),
            2021,
            seed,
            null,
            false);

    // Push 6 newer early skips so the oldest entry evicts
    for (int i = 1; i <= 6; i++) {
      context.recordEarlySkip(
          new Track("skip_" + i, "Skip " + i, "Artist " + i, 200, "http://" + i),
          List.of("jazz"));
    }

    double afterEviction =
        context.calculateContinuity(
            new Track("c0", "Other", "Old Skipped Artist", 200, "http://c0"),
            List.of("indie"),
            2021,
            seed,
            null,
            false);

    assertTrue(
        afterEviction > penalized,
        "Old early skip beyond the bounded window should no longer penalize continuity");
  }

  @Test
  void onlyCompletedAdjacentStationsCarryOverAndSkippingResetsThem() {
    var context = new SessionContext();
    var seed = new Track("one", "First", "First artist", 180, "url");
    var next = new Track("two", "Second", "Second artist", 180, "url");
    var unrelated = new Track("three", "Third", "Third artist", 180, "url");
    var neighbors = List.of(new RecommendationCandidate(next, 0,
        RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false, seed.id(), 0));
    assertTrue(context.relatedRadio(seed, neighbors).isEmpty());
    assertTrue(context.relatedRadio(next, neighbors).isEmpty());
    context.recordCompletedTrack(seed, List.of(), 0, null);
    assertTrue(context.relatedRadio(unrelated, neighbors).isEmpty());
    assertEquals(neighbors, context.relatedRadio(next, neighbors));
    context.recordEarlySkip(next, List.of());
    assertTrue(context.relatedRadio(next, neighbors).isEmpty());
  }

  @Test
  void stationSurvivesAutoplayAndResetsOnManualChangeOrSkippingTheOriginal() {
    SessionContext session = new SessionContext();
    Track chosen = new Track("seed", "Start", "First Artist", 180, "url");
    Track next = new Track("next", "Next", "New Artist", 180, "url");
    var radio = List.of(new RecommendationCandidate(next, 0,
        RecommendationCandidate.Source.YOUTUBE_RADIO, "Radio", false, chosen.id(), 0));
    session.startStation(chosen);
    // A preload can arrive before the first completion.
    assertNull(session.stationFor(chosen, radio));
    for (int i = 0; i < 15; i++) {
      session.recordCompletedTrack(new Track("i" + i, "Song " + i, "Artist " + i, 180, "url"),
          List.of(), 0, null);
    }
    assertEquals(radio, session.stationFor(next, List.of()).radio());
    session.recordEarlySkip(next, List.of());
    assertEquals(chosen, session.stationFor(next, List.of()).seed());
    session.startStation(next);
    // A late request for an old song cannot overwrite the new station.
    assertEquals(next, session.stationFor(chosen, radio).seed());
    assertTrue(session.stationFor(chosen, radio).radio().isEmpty());
    session.recordEarlySkip(next, List.of());
    assertNull(session.stationFor(chosen, radio));
    session.startStation(chosen);
    session.recordCompletedTrack(next, List.of(), 0, null);
    session.recordEarlySkip(chosen, List.of());
    assertTrue(session.transitionHistory(chosen).prior().isEmpty());
  }

  @Test
  void onlyDistinctCompletedDirectNeighborsCanExpandTheStation() {
    var session = new SessionContext();
    Track seed = new Track("start", "First", "Original", 180, "url");
    session.startStation(seed);
    List<RecommendationCandidate> radio = new java.util.ArrayList<>();
    for (int i = 0; i < 3; i++) {
      var neighbor = new Track("n" + i, "Song " + i, "Artist " + i, 180, "url");
      radio.add(new RecommendationCandidate(neighbor, 0,
          RecommendationCandidate.Source.YOUTUBE_RADIO, "", false, seed.id(), i));
    }
    session.stationFor(seed, radio);
    Track discovery = new Track("fresh", "New", "Fresh Artist", 180, "url");
    Track unrelated = new Track("x", "Other", "Other Artist", 180, "url");
    for (Track current : List.of(unrelated, radio.get(0).track(), radio.get(0).track(),
        radio.get(1).track(), radio.get(2).track())) {
      var candidate = new RecommendationCandidate(discovery, 0,
          RecommendationCandidate.Source.YOUTUBE_RADIO, "", false, current.id(), 0);
      // Duplicate results and duplicate requests must not count as extra votes.
      var results = List.of(candidate, candidate);
      assertTrue(session.stationFor(current, results).discoveries().isEmpty());
      session.relatedRadio(current, results);
      session.recordCompletedTrack(current, List.of(), 0, null);
      session.stationFor(current, results);
    }
    var station = session.stationFor(discovery, List.of());
    assertEquals(List.of(discovery), station.discoveries().stream()
        .map(RecommendationCandidate::track).toList());
    session.startStation(unrelated);
    assertTrue(session.stationFor(discovery, List.of()).discoveries().isEmpty());
  }

  @Test
  void artistContinuityScalesWithRelationshipStrength() {
    var profile = new PlayerTasteProfile(java.util.UUID.randomUUID());
    var context = new SessionContext();
    var seed = new Track("a", "Origin", "Primary", 200, "");
    var artist = new Track("b", "Next", "Neighbor", 200, "");
    for (double weight : List.of(0.0, 0.1, 0.5, 1.0)) {
      profile.registerLineage("Primary", "Neighbor", weight);
      assertEquals(0.25 * 0.75 * weight / 0.4,
          context.calculateContinuity(artist, List.of(), 0, seed, profile, false), 1e-9);
    }
  }
}
