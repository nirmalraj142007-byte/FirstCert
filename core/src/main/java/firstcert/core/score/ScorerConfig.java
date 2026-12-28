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
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Every number of {@link Scorer}, from {@code config/scorer-v1.json}, and its word lists.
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
 * @param stopwords brands whose matches all score 0
 * @param ordinaryWords a TYPO or APPROX match of exactly this text scores 0
 * @param approxMinBrandLength an APPROX match of a shorter brand scores 0
 * @param scoreFloor alerts with a lower score are not stored
 * @param keywords lowercase words
 * @param sha256 identifies the four files and the rules of {@link Scorer}, in hex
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
    Set<String> stopwords,
    Set<String> ordinaryWords,
    int approxMinBrandLength,
    double scoreFloor,
    Set<String> keywords,
    String sha256) {
  private static final Pattern KEYWORD = Pattern.compile("[a-z]+");
  private static final Pattern LABEL_TEXT = Pattern.compile("[a-z0-9_-]+");

  public ScorerConfig {
    stopwords = Set.copyOf(stopwords);
    ordinaryWords = Set.copyOf(ordinaryWords);
    keywords = Set.copyOf(keywords);
  }

  /**
   * Reads the JSON file and the three word lists it names, one word per line, next to it.
   *
   * @throws ScorerConfigException if one of them is malformed
   */
  public static ScorerConfig load(Path json) {
    byte[] config = read(json);
    JsonNode root = parse(json, config);
    byte[] keywords = read(json.resolveSibling(text(root, "keywordsFile")));
    byte[] stopwords = read(json.resolveSibling(text(root, "stopwordsFile")));
    byte[] ordinaryWords = read(json.resolveSibling(text(root, "ordinaryWordsFile")));
    JsonNode weights = root.path("typeWeights");
    JsonNode maxHyphens = root.path("maxHyphens");
    check(maxHyphens.isInt() && maxHyphens.intValue() >= 0, "bad maxHyphens");
    JsonNode approxMin = root.path("approxMinBrandLength");
    check(approxMin.isInt() && approxMin.intValue() >= 0, "bad approxMinBrandLength");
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
        words(stopwords, LABEL_TEXT),
        words(ordinaryWords, LABEL_TEXT),
        approxMin.intValue(),
        number(root, "scoreFloor"),
        words(keywords, KEYWORD),
        Hashing.sha256()
            .newHasher()
            .putInt(Scorer.RULES_VERSION)
            .putInt(config.length)
            .putBytes(config)
            .putInt(keywords.length)
            .putBytes(keywords)
            .putInt(stopwords.length)
            .putBytes(stopwords)
            .putBytes(ordinaryWords)
            .hash()
            .toString());
  }

  /** This configuration with other values for everything that tuning may change. */
  public ScorerConfig withTuning(
      Set<String> stopwords,
      Set<String> ordinaryWords,
      int approxMinBrandLength,
      double scoreFloor) {
    String sha =
        Hashing.sha256()
            .hashString(
                String.join(
                    "\n",
                    sha256,
                    new TreeSet<>(stopwords).toString(),
                    new TreeSet<>(ordinaryWords).toString(),
                    approxMinBrandLength + " " + scoreFloor),
                StandardCharsets.UTF_8)
            .toString();
    return new ScorerConfig(
        exactInLongerRegistrableLabel,
        exactInSubdomain,
        typoD1,
        typoD2,
        approx,
        rankOffset,
        insideWordFactor,
        keywordBonus,
        hyphenBonus,
        maxHyphens,
        stopwords,
        ordinaryWords,
        approxMinBrandLength,
        scoreFloor,
        keywords,
        sha);
  }

  private static Set<String> words(byte[] file, Pattern allowed) {
    Set<String> words =
        new String(file, StandardCharsets.UTF_8)
            .lines()
            .map(String::strip)
            .filter(l -> !l.isEmpty())
            .collect(Collectors.toSet());
    for (String w : words) {
      if (!allowed.matcher(w).matches()) {
        throw new ScorerConfigException(Reason.MALFORMED_KEYWORDS, "bad word " + w);
      }
    }
    return words;
  }

  private static String text(JsonNode node, String field) {
    JsonNode v = node.path(field);
    check(v.isTextual(), "missing text field " + field);
    return v.textValue();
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
