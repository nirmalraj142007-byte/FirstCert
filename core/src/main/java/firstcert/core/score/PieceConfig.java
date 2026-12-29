package firstcert.core.score;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * What {@link PieceScorer} needs, from {@code config/scorer-v3.json}, which {@code
 * scripts/scorer_v3.py} writes, and the files it names.
 *
 * @param base added to the weights of every name
 * @param weights of the features, from a binary file: hashes, never texts
 * @param sha256 identifies the files and the rules of {@link PieceScorer}, in hex
 */
record PieceConfig(
    double base,
    PieceWeights weights,
    Set<String> keywords,
    Set<String> serviceLabels,
    Map<String, Set<MatchClass>> suppressed,
    Set<String> ordinaryWords,
    int approxMinBrandLength,
    double scoreFloor,
    String sha256) {
  /** What the configuration file has as {@code model}. */
  static final String MODEL = "hashed-linear";

  PieceConfig {
    keywords = Set.copyOf(keywords);
    serviceLabels = Set.copyOf(serviceLabels);
    suppressed = Map.copyOf(suppressed);
    ordinaryWords = Set.copyOf(ordinaryWords);
  }

  /**
   * Reads the JSON file and the files it names, next to it.
   *
   * @throws ScorerConfigException if one of them is malformed
   */
  static PieceConfig load(Path json) {
    byte[] config = ScorerConfig.read(json);
    JsonNode root = ScorerConfig.parse(json, config);
    ScorerConfig.check(ScorerConfig.text(root, "model").equals(MODEL), "unknown model");
    WeightConfig.Lists lists = WeightConfig.Lists.read(json, root);
    byte[] weights = ScorerConfig.read(json.resolveSibling(ScorerConfig.text(root, "weightsFile")));
    Hasher hash = Hashing.sha256().newHasher().putInt(PieceScorer.RULES_VERSION);
    hash.putInt(config.length).putBytes(config);
    lists.addTo(hash);
    hash.putInt(weights.length).putBytes(weights);
    double floor = WeightConfig.weight(root, "scoreFloor");
    ScorerConfig.check(floor > 0, "scoreFloor must be above 0");
    return new PieceConfig(
        WeightConfig.weight(root, "base"),
        new PieceWeights(weights),
        lists.keywords(),
        lists.serviceLabels(),
        lists.suppressed(),
        lists.ordinaryWords(),
        lists.approxMinBrandLength(),
        floor,
        hash.hash().toString());
  }
}
