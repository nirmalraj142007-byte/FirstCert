package firstcert.core.score;

import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Scorer v2: the score of a match is the sum of one weight for each of its features, all of them
 * from {@link WeightConfig}. The weights are those of a logistic regression, moved so that 0 means
 * as suspicious as the average matched domain of its training data. A negative sum and an ignored
 * match score 0. Thread-safe.
 */
public final class WeightScorer implements NameScorer {
  /** Part of {@link WeightConfig#sha256}: raise it when the same numbers give other scores. */
  static final int RULES_VERSION = 1_001;

  private final WeightConfig config;
  private final FeatureExtractor features;

  /** By brand id. */
  private final double[] brands;

  /**
   * @param watchlist the one of the index that gives the matches
   */
  public WeightScorer(WeightConfig config, Watchlist watchlist) {
    this.config = config;
    this.features = FeatureExtractor.of(config, watchlist);
    this.brands = new double[watchlist.brands().size()];
    for (Brand b : watchlist.brands()) {
      brands[b.id()] = config.brands().getOrDefault(b.label(), config.otherBrands());
    }
  }

  @Override
  public List<ScoredMatch> rate(NormalizedName n, List<Match> matches) {
    return ScoredMatch.each(matches, scores(n, matches));
  }

  /** The score of each of a name's matches, in their order; 0 for a match that is ignored. */
  public double[] scores(NormalizedName n, List<Match> matches) {
    return Arrays.stream(features.of(n, matches))
        .mapToDouble(f -> f == null || f.suppressed() ? 0 : Math.max(0, sum(f)))
        .toArray();
  }

  /** The features of each match, in their order; null for a match that is always ignored. */
  public @Nullable MatchFeatures[] features(NormalizedName n, List<Match> matches) {
    return features.of(n, matches);
  }

  /** The sum of the weights. */
  double sum(MatchFeatures f) {
    int length = 0;
    while (length < config.lengthUpTo().size() && f.length() > config.lengthUpTo().get(length)) {
      length++;
    }
    return config.base()
        + brands[f.brandId()]
        + config.suffixes().getOrDefault(f.suffix(), config.otherSuffixes())
        + config.matchClass().getOrDefault(f.matchClass(), 0.0)
        + config.place().getOrDefault(f.place(), 0.0)
        + (f.keyword() ? config.keyword() : 0)
        + step(config.digits(), f.digits())
        + step(config.hyphens(), f.hyphens())
        + config.lengths().get(length);
  }

  private static double step(List<Double> weights, int count) {
    return weights.get(Math.min(count, weights.size() - 1));
  }

  @Override
  public double scoreFloor() {
    return config.scoreFloor();
  }

  @Override
  public String sha256() {
    return config.sha256();
  }
}
