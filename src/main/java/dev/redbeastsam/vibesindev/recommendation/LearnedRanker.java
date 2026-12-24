package dev.redbeastsam.vibesindev.recommendation;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.logging.Logger;

/**
 * Offline-learned logistic regression ranker that predicts P(completion >= 0.8).
 *
 * <p>Supports:
 *
 * <ul>
 *   <li>Shadow mode (default true): computes learned scores and logs telemetry while serving
 *       heuristic rankings.
 *   <li>Active mode (shadow = false): blends heuristic and learned scores via {@code blendAlpha *
 *       learned + (1 - alpha) * heuristic}.
 *   <li>Safe failure: a missing or corrupted weights file logs a single warning and seamlessly
 *       falls back to heuristic ranking.
 * </ul>
 */
public final class LearnedRanker implements CandidateRanker {
  public record TrainingResult(
      boolean trained, int sampleCount, double avgLogLoss, String message) {}

  private record FeatureMapping(String jsonKey, String modelKey) {}

  private record ParsedSample(double[] features, double label, double weight) {}

  private static final Logger LOGGER = Logger.getLogger(LearnedRanker.class.getName());
  private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();
  private static final int MIN_TRAINING_SAMPLES = 10;
  private static final int SGD_EPOCHS = 40;
  private static final double SGD_LEARNING_RATE = 0.05;
  private static final double SGD_L2_LAMBDA = 0.01;
  private static final double MIN_PROPENSITY = 0.05;
  private static final double MAX_IPS_WEIGHT = 10.0;
  private static final List<FeatureMapping> FEATURE_MAPPINGS =
      List.of(
          new FeatureMapping("genreCosine", "genre_match"),
          new FeatureMapping("artistAffinity", "artist_affinity"),
          new FeatureMapping("continuity", "continuity"),
          new FeatureMapping("familiarity", "familiarity"),
          new FeatureMapping("quality", "quality"),
          new FeatureMapping("novelty", "novelty"));

  private final Map<String, Double> weights = new HashMap<>();
  private volatile double intercept = 0.0;
  private volatile String version = "unknown";
  private volatile boolean loaded = false;
  private volatile boolean shadowMode = true;
  private volatile double blendAlpha = 0.50;
  private boolean warnedFailure = false;

  public LearnedRanker() {}

  public LearnedRanker(boolean shadowMode, double blendAlpha) {
    this.shadowMode = shadowMode;
    this.blendAlpha = Double.isFinite(blendAlpha) ? Math.clamp(blendAlpha, 0.0, 1.0) : 0.5;
  }

  private boolean failLoad(String warningMessage) {
    if (!warnedFailure) {
      LOGGER.warning(warningMessage);
      warnedFailure = true;
    }
    this.loaded = false;
    return false;
  }

  public synchronized boolean loadFromFile(File file) {
    if (file == null || !file.exists() || !file.isFile()) {
      return failLoad(
          "[VibesInDev] Learned ranker weights file not found ("
              + (file != null ? file.getPath() : "null")
              + "). Serving heuristic baseline.");
    }

    try (FileReader reader = new FileReader(file, StandardCharsets.UTF_8)) {
      return parseJsonObject(JsonParser.parseReader(reader).getAsJsonObject());
    } catch (Exception e) {
      return failLoad(
          "[VibesInDev] Failed to parse learned ranker weights file: "
              + e.getMessage()
              + ". Falling back to heuristic.");
    }
  }

  public synchronized boolean loadFromJson(String jsonContent) {
    if (jsonContent == null || jsonContent.isBlank()) {
      this.loaded = false;
      return false;
    }

    try {
      return parseJsonObject(JsonParser.parseString(jsonContent).getAsJsonObject());
    } catch (Exception e) {
      return failLoad("[VibesInDev] Failed to parse weights JSON: " + e.getMessage());
    }
  }

  private boolean parseJsonObject(JsonObject json) {
    if (json == null) return false;
    if (!json.has("weights") || !json.get("weights").isJsonObject()) return failLoad("Missing model weights");
    String nextVersion = json.has("version") ? json.get("version").getAsString() : "unknown";
    double bias = json.has("intercept") ? json.get("intercept").getAsDouble() : 0.0;
    if (!Double.isFinite(bias)) return failLoad("Invalid model intercept");
    Map<String, Double> parsed = new HashMap<>();
    for (var entry : json.getAsJsonObject("weights").entrySet()) {
      double weight = entry.getValue().getAsDouble();
      if (!Double.isFinite(weight)) return failLoad("Invalid model weight");
      parsed.put(entry.getKey(), weight);
    }
    if (parsed.isEmpty()) return failLoad("Empty model weights");
    weights.clear();
    weights.putAll(parsed);
    version = nextVersion;
    intercept = bias;
    loaded = true;
    return true;
  }

  public boolean isLoaded() {
    return loaded;
  }

  public boolean isShadowMode() {
    return shadowMode;
  }

  public void setShadowMode(boolean shadowMode) {
    this.shadowMode = shadowMode;
  }

  public void setBlendAlpha(double blendAlpha) {
    this.blendAlpha = Double.isFinite(blendAlpha) ? Math.clamp(blendAlpha, 0.0, 1.0) : 0.5;
  }

  public String getVersion() {
    return version;
  }

  public double getIntercept() {
    return intercept;
  }

  /**
   * Computes the logistic probability score P(completion >= 0.8) for the given features.
   *
   * @param features normalized feature vector [0, 1]
   * @return predicted completion probability in [0.0, 1.0]
   */
  public synchronized double computeLearnedScore(Map<String, Double> features) {
    if (!loaded || features == null) {
      return 0.50; // Neutral prior
    }

    double z = this.intercept;
    for (Map.Entry<String, Double> entry : weights.entrySet()) {
      Double val = features.get(entry.getKey());
      double featVal = val != null && Double.isFinite(val) ? val : 0.50; // Neutral midpoint for missing features
      z += entry.getValue() * featVal;
    }

    return Double.isFinite(z) ? sigmoid(z) : 0.50;
  }

  private static double sigmoid(double z) {
    if (z < -40.0) return 0.0;
    if (z > 40.0) return 1.0;
    return 1.0 / (1.0 + Math.exp(-z));
  }

  /**
   * Trains the logistic regression ranker offline via IPS-weighted SGD with L2 regularization,
   * hot-reloads the in-memory weights, and optionally persists them atomically as UTF-8 JSON.
   */
  public synchronized TrainingResult trainFromSamples(
      List<TrackCache.TrainingSample> samples, File saveTarget) {
    List<ParsedSample> valid = new ArrayList<>();
    if (samples != null) {
      for (TrackCache.TrainingSample sample : samples) {
        ParsedSample parsed = parseTrainingSample(sample);
        if (parsed != null) {
          valid.add(parsed);
        }
      }
    }

    if (valid.size() < MIN_TRAINING_SAMPLES) {
      return new TrainingResult(false, valid.size(), 0.0, "Insufficient labeled samples");
    }

    int numFeatures = FEATURE_MAPPINGS.size();
    double[] theta = new double[numFeatures];
    double b = 0.0;

    List<ParsedSample> shuffled = new ArrayList<>(valid);
    Random rng = new Random(42L);
    for (int epoch = 0; epoch < SGD_EPOCHS; epoch++) {
      Collections.shuffle(shuffled, rng);
      for (ParsedSample sample : shuffled) {
        double z = b;
        for (int j = 0; j < numFeatures; j++) {
          z += theta[j] * sample.features()[j];
        }
        double pred = sigmoid(z);
        double err = pred - sample.label();
        double weightedErr = sample.weight() * err;

        b -= SGD_LEARNING_RATE * weightedErr;
        for (int j = 0; j < numFeatures; j++) {
          double grad = (weightedErr * sample.features()[j]) + (SGD_L2_LAMBDA * theta[j]);
          theta[j] -= SGD_LEARNING_RATE * grad;
        }
      }
    }

    double weightedLossSum = 0.0;
    double totalWeight = 0.0;
    for (ParsedSample sample : valid) {
      double z = b;
      for (int j = 0; j < numFeatures; j++) {
        z += theta[j] * sample.features()[j];
      }
      double p = Math.max(1e-12, Math.min(1.0 - 1e-12, sigmoid(z)));
      double y = sample.label();
      double loss = -((y * Math.log(p)) + ((1.0 - y) * Math.log(1.0 - p)));
      weightedLossSum += sample.weight() * loss;
      totalWeight += sample.weight();
    }
    double avgLogLoss = (totalWeight > 0.0) ? (weightedLossSum / totalWeight) : 0.0;

    String newVersion = "sgd-" + System.currentTimeMillis();
    Map<String, Double> newWeights = new LinkedHashMap<>();
    for (int j = 0; j < numFeatures; j++) {
      newWeights.put(FEATURE_MAPPINGS.get(j).modelKey(), theta[j]);
    }

    this.weights.clear();
    this.weights.putAll(newWeights);
    this.intercept = b;
    this.version = newVersion;
    this.loaded = true;
    this.warnedFailure = false;

    String message = "Trained " + newVersion + " on " + valid.size() + " samples";
    if (saveTarget != null) {
      try {
        writeWeightsAtomically(saveTarget, newVersion, b, newWeights);
      } catch (IOException e) {
        LOGGER.warning(
            "[VibesInDev] Failed to save trained ranker weights to "
                + saveTarget.getPath()
                + ": "
                + e.getMessage());
        message += " (failed to persist weights: " + e.getMessage() + ")";
      }
    }

    return new TrainingResult(true, valid.size(), avgLogLoss, message);
  }

  private static ParsedSample parseTrainingSample(TrackCache.TrainingSample sample) {
    if (sample == null) {
      return null;
    }

    Double label = resolveLabel(sample.outcome(), sample.completion());
    if (label == null) {
      return null;
    }

    JsonObject jsonObj = null;
    String featuresJson = sample.featuresJson();
    if (featuresJson != null && !featuresJson.isBlank()) {
      try {
        JsonElement parsed = JsonParser.parseString(featuresJson);
        if (!parsed.isJsonObject()) {
          return null;
        }
        jsonObj = parsed.getAsJsonObject();
      } catch (Exception ignored) {
        return null;
      }
    }

    double[] features = new double[FEATURE_MAPPINGS.size()];
    for (int j = 0; j < FEATURE_MAPPINGS.size(); j++) {
      FeatureMapping mapping = FEATURE_MAPPINGS.get(j);
      features[j] = extractFeatureValue(jsonObj, mapping.jsonKey(), mapping.modelKey());
    }

    double rawProb = sample.selectionProbability();
    double clampedProb = Math.max(MIN_PROPENSITY, Double.isFinite(rawProb) ? rawProb : MIN_PROPENSITY);
    double ipsWeight = Math.min(MAX_IPS_WEIGHT, 1.0 / clampedProb);
    return new ParsedSample(features, label, ipsWeight);
  }

  private static Double resolveLabel(String outcome, double completion) {
    if ("COMPLETED".equalsIgnoreCase(outcome)) {
      return 1.0;
    }
    if ("SKIPPED_EARLY".equalsIgnoreCase(outcome)) return 0.0;
    if ("SKIPPED_LATE".equalsIgnoreCase(outcome)) return completion < 0.50 ? 0.0 : null;
    // Only legacy samples without an explicit outcome can use the duration fallback.
    if (outcome != null && !outcome.isBlank()) return null;
    if (Double.isFinite(completion)) {
      if (completion >= 0.80) {
        return 1.0;
      }
      if (completion < 0.50) {
        return 0.0;
      }
    }
    return null;
  }

  private static double extractFeatureValue(
      JsonObject jsonObj, String jsonKey, String modelKey) {
    if (jsonObj == null) {
      return 0.50;
    }
    JsonElement elem = jsonObj.has(jsonKey) ? jsonObj.get(jsonKey) : jsonObj.get(modelKey);
    if (elem == null || elem.isJsonNull()) {
      return 0.50;
    }
    try {
      double value = elem.getAsDouble();
      return Double.isFinite(value) ? value : 0.50;
    } catch (Exception ignored) {
      return 0.50;
    }
  }

  private static void writeWeightsAtomically(
      File saveTarget, String version, double intercept, Map<String, Double> weights)
      throws IOException {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("version", version);
    payload.put("intercept", intercept);
    payload.put("weights", weights);
    String json = PRETTY_GSON.toJson(payload);

    Path targetPath = saveTarget.toPath();
    Path parent = targetPath.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }

    Path dir = (parent != null) ? parent : Path.of(".");
    Path tempFile = Files.createTempFile(dir, targetPath.getFileName().toString() + ".", ".tmp");
    try {
      Files.writeString(tempFile, json, StandardCharsets.UTF_8);
      try {
        Files.move(
            tempFile,
            targetPath,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException ignored) {
        Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(tempFile);
    }
  }

  /**
   * Blends the candidate's heuristic score and learned score based on shadow mode and alpha.
   *
   * @param heuristicScore baseline heuristic score [0, 1]
   * @param learnedScore model predicted score [0, 1]
   * @return final decision score
   */
  public double blend(double heuristicScore, double learnedScore) {
    if (!loaded || shadowMode) {
      return heuristicScore;
    }
    return (blendAlpha * learnedScore) + ((1.0 - blendAlpha) * heuristicScore);
  }

  @Override
  public double score(
      RecommendationCandidate candidate, Map<String, Double> features, RecommendationMode mode) {
    double heuristic = (candidate != null) ? candidate.score() : 0.50;
    if (!loaded) {
      return heuristic;
    }
    double learned = computeLearnedScore(features);
    return blend(heuristic, learned);
  }
}
