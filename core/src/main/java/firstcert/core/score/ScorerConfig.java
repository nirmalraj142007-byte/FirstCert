package firstcert.core.score;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.hash.Hashing;
import firstcert.core.score.ScorerConfigException.Reason;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Every number of {@link Scorer}, from {@code config/scorer-v1.json}, and its keywords.
 *
 * @param exactInLongerRegistrableLabel weight of a brand inside a longer registrable label
 * @param exactInSubdomain weight of a brand in a subdomain label, and of a registrable label that
 *     is the brand itself, under another public suffix
 * @param typoD1 weight of a typo with one edit
 * @param typoD2 weight of a typo with two edits
 * @param approx weight of an approximate match inside a label
 * @param rankOffset added to the Tranco rank before its logarithm is taken
 * @param insideWordFactor applied to a match with a letter directly before or after it that does
 *     not belong to a keyword
 * @param keywordBonus added once if the name has a keyword besides the match
 * @param hyphenBonus added for every hyphen of the name, up to {@code maxHyphens}
 * @param scoreFloor alerts with a lower score are not stored
 * @param keywords lowercase words
 * @param sha256 identifies the two files and the rules of {@link Scorer}, in hex
 */
public record ScorerConfig(
    double exactInLongerRegistrableLabel,
    double exactInSubdomain,
    double typoD1,
    double typoD2,
    double approx,
    double rankOffset,
    double insideWordFactor,
    double keywordBonus,
    double hyphenBonus,
    int maxHyphens,
    double scoreFloor,
    Set<String> keywords,
    String sha256) {
  private static final Pattern KEYWORD = Pattern.compile("[a-z]+");

  public ScorerConfig {
    keywords = Set.copyOf(keywords);
  }

  /**
   * Reads the JSON file and the keywords file it names, one word per line, next to it.
   *
   * @throws ScorerConfigException if one of them is malformed
   */
  public static ScorerConfig load(Path json) {
    byte[] config = read(json);
    JsonNode root = parse(json, config);
    JsonNode file = root.path("keywordsFile");
    check(file.isTextual(), "missing text field keywordsFile");
    byte[] words = read(json.resolveSibling(file.textValue()));
    JsonNode weights = root.path("typeWeights");
    JsonNode maxHyphens = root.path("maxHyphens");
    check(maxHyphens.isInt() && maxHyphens.intValue() >= 0, "bad maxHyphens");
    // Above 0: rank 1 would otherwise have the logarithm 0 and no weight.
    double rankOffset = number(root, "rankOffset");
    check(rankOffset > 0, "rankOffset must be above 0");
    return new ScorerConfig(
        number(weights, "EXACT_IN_LONGER_REGISTRABLE_LABEL"),
        number(weights, "EXACT_IN_SUBDOMAIN"),
        number(weights, "TYPO_D1"),
        number(weights, "TYPO_D2"),
        number(weights, "APPROX"),
        rankOffset,
        number(root, "insideWordFactor"),
        number(root, "keywordBonus"),
        number(root, "hyphenBonus"),
        maxHyphens.intValue(),
        number(root, "scoreFloor"),
        keywords(words),
        Hashing.sha256()
            .newHasher()
            .putInt(Scorer.RULES_VERSION)
            .putInt(config.length)
            .putBytes(config)
            .putBytes(words)
            .hash()
            .toString());
  }

  private static Set<String> keywords(byte[] file) {
    Set<String> words =
        new String(file, StandardCharsets.UTF_8)
            .lines()
            .map(String::strip)
            .filter(l -> !l.isEmpty())
            .collect(Collectors.toSet());
    for (String w : words) {
      if (!KEYWORD.matcher(w).matches()) {
        throw new ScorerConfigException(Reason.MALFORMED_KEYWORDS, "bad keyword " + w);
      }
    }
    return words;
  }

  private static double number(JsonNode node, String field) {
    JsonNode v = node.path(field);
    check(v.isNumber() && v.doubleValue() >= 0, "missing or negative number " + field);
    return v.doubleValue();
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new ScorerConfigException(Reason.MALFORMED_CONFIG, message);
    }
  }

  private static JsonNode parse(Path json, byte[] content) {
    try {
      return new ObjectMapper().readTree(content);
    } catch (JsonProcessingException e) {
      throw new ScorerConfigException(
          Reason.MALFORMED_CONFIG, json + ": " + e.getOriginalMessage());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + json, e);
    }
  }

  private static byte[] read(Path file) {
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
  }
}
