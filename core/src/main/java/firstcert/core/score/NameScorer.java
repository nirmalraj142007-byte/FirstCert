package firstcert.core.score;

import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Watchlist;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** Tells how much the matches of a name look like phishing. Implementations are thread-safe. */
public sealed interface NameScorer permits Scorer, WeightScorer {

  /**
   * The scorer that a configuration file describes: {@link WeightScorer} if it names a model,
   * otherwise {@link Scorer}.
   *
   * @param watchlist the one of the index that gives the matches
   */
  static NameScorer load(Path json, Watchlist watchlist) {
    return WeightConfig.isOne(json)
        ? new WeightScorer(WeightConfig.load(json), watchlist)
        : new Scorer(ScorerConfig.load(json), watchlist);
  }

  /** The score of each of a name's matches, in their order; 0 for a match that is ignored. */
  double[] scores(NormalizedName n, List<Match> matches);

  /** Alerts with a lower score are not stored. */
  double scoreFloor();

  /** Identifies the configuration with its word lists and the rules, in hex. */
  String sha256();

  /** The score of a name: the highest one of its matches, or 0 without a match. */
  default double score(NormalizedName n, List<Match> matches) {
    return Arrays.stream(scores(n, matches)).max().orElse(0);
  }
}
