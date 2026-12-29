package firstcert.core.score;

import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Watchlist;
import java.util.List;

/**
 * Scorer v3: the score of a name is the sum of the weights of its {@link PieceFeatures} and a
 * constant, or 0 if that is negative. It scores names without a brand too. The weights are those of
 * a linear model, moved so that 0 means as suspicious as the average name of its training data.
 * Thread-safe.
 */
public final class PieceScorer implements NameScorer {
  /** Part of {@link PieceConfig#sha256}: raise it when the same files give other scores. */
  static final int RULES_VERSION = 2_001;

  private final PieceConfig config;
  private final PieceFeatures features;

  /**
   * @param watchlist the one of the index that gives the matches
   */
  PieceScorer(PieceConfig config, Watchlist watchlist) {
    this.config = config;
    this.features =
        new PieceFeatures(
            new FeatureExtractor(
                config.keywords(),
                config.serviceLabels(),
                config.suppressed(),
                config.ordinaryWords(),
                config.approxMinBrandLength(),
                watchlist),
            watchlist);
  }

  @Override
  public List<ScoredMatch> rate(NormalizedName n, List<Match> matches) {
    PieceFeatures.Name name = features.of(n, matches);
    double sum = config.base();
    for (int feature : name.features()) {
      sum += config.weights().of(feature);
    }
    return name.best() == null && sum <= 0
        ? List.of()
        : List.of(new ScoredMatch(name.best(), Math.max(0, sum)));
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
