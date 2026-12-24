package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@SuppressWarnings("null")
public class LearnedRankerTrainerTest {
  private Path tempDir;

  @BeforeEach
  public void setUp() throws Exception {
    tempDir = Files.createTempDirectory("learned_ranker_trainer_test_");
  }

  @AfterEach
  public void tearDown() throws Exception {
    if (tempDir != null && Files.exists(tempDir)) {
      Files.walk(tempDir).sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
    }
  }

  @Test
  @DisplayName("Training requires at least 10 valid labeled samples and skips ambiguous ones")
  public void testInsufficientLabeledSamples() {
    LearnedRanker ranker = new LearnedRanker();
    List<TrackCache.TrainingSample> samples = new ArrayList<>();

    // 8 clear samples + 4 ambiguous samples (completion in [0.50, 0.80) with null outcome)
    for (int i = 0; i < 8; i++) {
      samples.add(
          new TrackCache.TrainingSample(
              "{\"genreCosine\": 0.9, \"artistAffinity\": 0.8}", 0.5, 0.95, "COMPLETED"));
    }
    for (int i = 0; i < 4; i++) {
      samples.add(
          new TrackCache.TrainingSample("{\"genreCosine\": 0.5}", 0.5, 0.65, null));
    }

    File saveTarget = tempDir.resolve("nested/weights.json").toFile();
    LearnedRanker.TrainingResult result = ranker.trainFromSamples(samples, saveTarget);

    assertFalse(result.trained());
    assertEquals(8, result.sampleCount());
    assertEquals("Insufficient labeled samples", result.message());
    assertFalse(ranker.isLoaded());
    assertFalse(saveTarget.exists());
  }

  @Test
  @DisplayName("IPS-weighted SGD learns positive weights, hot-reloads, and persists JSON")
  public void testSgdTrainingHotReloadAndPersistence() throws Exception {
    LearnedRanker ranker = new LearnedRanker(false, 1.0);
    List<TrackCache.TrainingSample> samples = new ArrayList<>();

    // Positive samples: high genreCosine & artistAffinity, low novelty
    for (int i = 0; i < 12; i++) {
      String json =
          String.format(
              "{\"genreCosine\": %.2f, \"artistAffinity\": %.2f, \"continuity\": 0.80,"
                  + " \"familiarity\": 0.70, \"quality\": 0.85, \"novelty\": 0.15}",
              0.85 + (i % 3) * 0.05, 0.80 + (i % 2) * 0.10);
      // Mix outcome-based and completion-threshold-based positive labels
      String outcome = (i % 2 == 0) ? "COMPLETED" : null;
      double completion = (i % 2 == 0) ? 0.92 : 0.85;
      samples.add(new TrackCache.TrainingSample(json, 0.25, completion, outcome));
    }

    // Negative samples: low genreCosine & artistAffinity, high novelty
    for (int i = 0; i < 12; i++) {
      String json =
          String.format(
              "{\"genreCosine\": %.2f, \"artistAffinity\": %.2f, \"continuity\": 0.20,"
                  + " \"familiarity\": 0.25, \"quality\": 0.40, \"novelty\": 0.95}",
              0.05 + (i % 3) * 0.05, 0.10 + (i % 2) * 0.05);
      String outcome = (i % 3 == 0) ? "SKIPPED_EARLY" : (i % 3 == 1 ? "SKIPPED_LATE" : null);
      double completion = (i % 3 == 2) ? 0.30 : 0.20;
      samples.add(new TrackCache.TrainingSample(json, 0.50, completion, outcome));
    }

    // Include one sample with null/missing feature keys (fallback to 0.5) and low propensity
    samples.add(
        new TrackCache.TrainingSample(
            "{\"genreCosine\": null, \"artistAffinity\": 0.95}", 0.01, 0.95, "COMPLETED"));
    // Include one ambiguous sample that must be skipped
    samples.add(new TrackCache.TrainingSample("{\"genreCosine\": 0.50}", 0.50, 0.65, ""));

    File saveTarget = tempDir.resolve("models/ranker_weights.json").toFile();
    LearnedRanker.TrainingResult result = ranker.trainFromSamples(samples, saveTarget);

    assertTrue(result.trained(), "Training should succeed: " + result.message());
    assertEquals(25, result.sampleCount());
    assertTrue(Double.isFinite(result.avgLogLoss()) && result.avgLogLoss() >= 0.0);
    assertTrue(result.avgLogLoss() < 0.40, "Expected low log loss on separable training data");

    // Hot-reloaded state
    assertTrue(ranker.isLoaded());
    assertTrue(ranker.getVersion().startsWith("sgd-"));

    Map<String, Double> positiveFeats =
        Map.of(
            "genre_match", 0.95,
            "artist_affinity", 0.90,
            "continuity", 0.85,
            "familiarity", 0.75,
            "quality", 0.85,
            "novelty", 0.15);
    Map<String, Double> negativeFeats =
        Map.of(
            "genre_match", 0.10,
            "artist_affinity", 0.10,
            "continuity", 0.20,
            "familiarity", 0.20,
            "quality", 0.35,
            "novelty", 0.95);

    double posScore = ranker.computeLearnedScore(positiveFeats);
    double negScore = ranker.computeLearnedScore(negativeFeats);
    assertTrue(posScore > 0.70, "Expected high predicted probability for positive features: " + posScore);
    assertTrue(negScore < 0.30, "Expected low predicted probability for negative features: " + negScore);
    assertTrue(posScore > negScore);

    // Persisted JSON inspection & reload into a fresh LearnedRanker
    assertTrue(saveTarget.exists());
    String rawJson = Files.readString(saveTarget.toPath(), StandardCharsets.UTF_8);
    JsonObject parsed = JsonParser.parseString(rawJson).getAsJsonObject();
    assertEquals(ranker.getVersion(), parsed.get("version").getAsString());
    assertEquals(ranker.getIntercept(), parsed.get("intercept").getAsDouble(), 1e-9);
    JsonObject weightsObj = parsed.getAsJsonObject("weights");
    assertTrue(weightsObj.get("genre_match").getAsDouble() > 0.0);
    assertTrue(weightsObj.get("artist_affinity").getAsDouble() > 0.0);
    assertTrue(weightsObj.get("novelty").getAsDouble() < 0.0);

    LearnedRanker reloaded = new LearnedRanker();
    assertTrue(reloaded.loadFromFile(saveTarget));
    assertEquals(ranker.getVersion(), reloaded.getVersion());
    assertEquals(ranker.getIntercept(), reloaded.getIntercept(), 1e-9);
    assertEquals(posScore, reloaded.computeLearnedScore(positiveFeats), 1e-9);
    assertEquals(negScore, reloaded.computeLearnedScore(negativeFeats), 1e-9);
  }

  @Test
  @DisplayName("Clipped IPS weighting amplifies rare low-propensity samples compared to uniform")
  public void testInversePropensityWeightingInfluence() {
    // Construct a dataset where high-propensity majority says feature A is mildly negative,
    // while low-propensity (0.05 -> 10x weight) minority says feature A is strongly positive.
    List<TrackCache.TrainingSample> samples = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      samples.add(
          new TrackCache.TrainingSample(
              "{\"genreCosine\": 1.0, \"artistAffinity\": 0.0, \"continuity\": 0.5,"
                  + " \"familiarity\": 0.5, \"quality\": 0.5, \"novelty\": 0.5}",
              1.0,
              0.20,
              "SKIPPED_EARLY"));
    }
    for (int i = 0; i < 4; i++) {
      samples.add(
          new TrackCache.TrainingSample(
              "{\"genreCosine\": 1.0, \"artistAffinity\": 0.0, \"continuity\": 0.5,"
                  + " \"familiarity\": 0.5, \"quality\": 0.5, \"novelty\": 0.5}",
              0.01, // clipped to 0.05 -> w = 10.0 (total positive weight = 40 vs negative = 10)
              0.95,
              "COMPLETED"));
    }

    LearnedRanker ipsRanker = new LearnedRanker();
    LearnedRanker.TrainingResult result = ipsRanker.trainFromSamples(samples, null);
    assertTrue(result.trained());

    double score =
        ipsRanker.computeLearnedScore(
            Map.of(
                "genre_match", 1.0,
                "artist_affinity", 0.0,
                "continuity", 0.5,
                "familiarity", 0.5,
                "quality", 0.5,
                "novelty", 0.5));
    assertTrue(
        score > 0.60,
        "IPS weighting (4 * 10.0 vs 10 * 1.0) should push prediction above 0.60, got " + score);
  }

  @Test
  void nonListeningOutcomesAndAmbiguousSkipsCannotTrainTheModel() {
    var samples = new ArrayList<TrackCache.TrainingSample>();
    for (String outcome : List.of("MANUAL_STOP", "DISCONNECTED", "AFK_OR_UNKNOWN",
        "REPEATED", "REQUEUED", "UNKNOWN")) {
      for (double completion : List.of(0.01, 0.99)) {
        samples.add(new TrackCache.TrainingSample("{}", 0.5, completion, outcome));
      }
    }
    samples.add(new TrackCache.TrainingSample("{}", 0.5, 0.65, "SKIPPED_LATE"));
    var result = new LearnedRanker().trainFromSamples(samples, tempDir.resolve("weights.json").toFile());
    assertEquals(0, result.sampleCount());
    assertFalse(result.trained());
  }
}
