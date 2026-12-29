package firstcert.core.score;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import firstcert.core.score.MatchFeatures.Place;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Every weight of {@link WeightScorer}, from {@code config/scorer-v2.json}, which {@code
 * scripts/train_scorer.py} writes, and its word lists.
 *
 * @param base added to every match
 * @param digits weight for 0, 1, ... digits; the last one also for more
 * @param hyphens weight for 0, 1, ... hyphens; the last one also for more
 * @param lengthUpTo the largest length of each step but the last
 * @param lengths weight of each step of the length, one more than {@code lengthUpTo}
 * @param brands brands with a weight of their own, by label
 * @param otherBrands the weight that all other brands share
 * @param suffixes public suffixes with a weight of their own
 * @param otherSuffixes the weight that all other suffixes share
 * @param suppressed for a brand, the classes of matches that score 0
 * @param ordinaryWords a TYPO or APPROX match of exactly this text scores 0
 * @param approxMinBrandLength an APPROX match of a shorter brand scores 0
 * @param scoreFloor alerts with a lower score are not stored
 * @param sha256 identifies the files and the rules of {@link WeightScorer}, in hex
 */
public record WeightConfig(
    double base,
    Map<MatchClass, Double> matchClass,
    Map<Place, Double> place,
    double keyword,
    List<Double> digits,
    List<Double> hyphens,
    List<Integer> lengthUpTo,
    List<Double> lengths,
    Map<String, Double> brands,
    double otherBrands,
    Map<String, Double> suffixes,
    double otherSuffixes,
    Map<String, Set<MatchClass>> suppressed,
    Set<String> ordinaryWords,
    int approxMinBrandLength,
    double scoreFloor,
    Set<String> keywords,
    Set<String> serviceLabels,
    String sha256) {
  private static final Pattern SERVICE_LABEL = Pattern.compile("[a-z0-9-]+");

  public WeightConfig {
    matchClass = Map.copyOf(matchClass);
    place = Map.copyOf(place);
    digits = List.copyOf(digits);
    hyphens = List.copyOf(hyphens);
    lengthUpTo = List.copyOf(lengthUpTo);
    lengths = List.copyOf(lengths);
    brands = Map.copyOf(brands);
    suffixes = Map.copyOf(suffixes);
    suppressed = Map.copyOf(suppressed);
    ordinaryWords = Set.copyOf(ordinaryWords);
    keywords = Set.copyOf(keywords);
    serviceLabels = Set.copyOf(serviceLabels);
  }

  /** The word lists that a configuration of v2 or v3 names, and the limit that goes with them. */
  record Lists(
      Set<String> keywords,
      Map<String, Set<MatchClass>> suppressed,
      Set<String> ordinaryWords,
      Set<String> serviceLabels,
      int approxMinBrandLength,
      List<byte[]> files) {

    static Lists read(Path json, JsonNode root) {
      List<byte[]> files = new ArrayList<>();
      for (String field :
          List.of("keywordsFile", "stopwordsFile", "ordinaryWordsFile", "serviceLabelsFile")) {
        files.add(ScorerConfig.read(json.resolveSibling(ScorerConfig.text(root, field))));
      }
      JsonNode approxMin = root.path("approxMinBrandLength");
      ScorerConfig.check(
          approxMin.isInt() && approxMin.intValue() >= 0, "bad approxMinBrandLength");
      return new Lists(
          ScorerConfig.words(files.get(0), ScorerConfig.KEYWORD),
          ScorerConfig.suppressed(files.get(1)),
          ScorerConfig.words(files.get(2), ScorerConfig.LABEL_TEXT),
          ScorerConfig.words(files.get(3), SERVICE_LABEL),
          approxMin.intValue(),
          files);
    }

    void addTo(Hasher hash) {
      files.forEach(f -> hash.putInt(f.length).putBytes(f));
    }
  }

  /**
   * Reads the JSON file and the word lists it names, next to it.
   *
   * @throws ScorerConfigException if one of them is malformed
   */
  public static WeightConfig load(Path json) {
    byte[] config = ScorerConfig.read(json);
    JsonNode root = ScorerConfig.parse(json, config);
    ScorerConfig.check(
        ScorerConfig.text(root, "model").equals("logistic-regression"), "unknown model");
    Lists lists = Lists.read(json, root);
    Hasher hash = Hashing.sha256().newHasher().putInt(WeightScorer.RULES_VERSION);
    hash.putInt(config.length).putBytes(config);
    lists.addTo(hash);

    Map<MatchClass, Double> matchClass = new EnumMap<>(MatchClass.class);
    for (MatchClass c : MatchClass.values()) {
      matchClass.put(c, weight(root.path("matchClass"), c.name()));
    }
    Map<Place, Double> place = new EnumMap<>(Place.class);
    for (Place p : Place.values()) {
      place.put(p, weight(root.path("place"), p.name()));
    }
    List<Integer> upTo = new ArrayList<>();
    root.path("labelLength").path("upTo").forEach(v -> upTo.add(v.asInt(-1)));
    for (int i = 0; i < upTo.size(); i++) {
      ScorerConfig.check(upTo.get(i) > (i == 0 ? 0 : upTo.get(i - 1)), "bad labelLength.upTo");
    }
    List<Double> lengths = weights(root.path("labelLength"), "weights");
    ScorerConfig.check(lengths.size() == upTo.size() + 1, "bad labelLength.weights");
    double floor = weight(root, "scoreFloor");
    ScorerConfig.check(floor > 0, "scoreFloor must be above 0");
    return new WeightConfig(
        weight(root, "base"),
        matchClass,
        place,
        weight(root, "keyword"),
        weights(root, "digits"),
        weights(root, "hyphens"),
        upTo,
        lengths,
        table(root, "brands"),
        weight(root, "otherBrands"),
        table(root, "suffixes"),
        weight(root, "otherSuffixes"),
        lists.suppressed(),
        lists.ordinaryWords(),
        lists.approxMinBrandLength(),
        floor,
        lists.keywords(),
        lists.serviceLabels(),
        hash.hash().toString());
  }

  static Set<String> serviceLabels(Path file) {
    return ScorerConfig.words(ScorerConfig.read(file), SERVICE_LABEL);
  }

  static double weight(JsonNode node, String field) {
    JsonNode v = node.path(field);
    ScorerConfig.check(v.isNumber(), "missing number " + field);
    return v.doubleValue();
  }

  private static List<Double> weights(JsonNode node, String field) {
    List<Double> out = new ArrayList<>();
    node.path(field)
        .forEach(v -> {
          ScorerConfig.check(v.isNumber(), "no number in " + field);
          out.add(v.doubleValue());
        });
    ScorerConfig.check(!out.isEmpty(), "missing list " + field);
    return out;
  }

  private static Map<String, Double> table(JsonNode node, String field) {
    ScorerConfig.check(node.path(field).isObject(), "missing table " + field);
    Map<String, Double> out = new HashMap<>();
    node.path(field)
        .properties()
        .forEach(e -> out.put(e.getKey(), weight(node.path(field), e.getKey())));
    return out;
  }
}
