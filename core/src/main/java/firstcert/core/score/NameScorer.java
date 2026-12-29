package firstcert.core.score;

import com.fasterxml.jackson.databind.JsonNode;
import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Watchlist;
import java.nio.file.Path;
import java.util.List;

/** Tells how much a name looks like phishing. Implementations are thread-safe. */
public sealed interface NameScorer permits Scorer, WeightScorer, PieceScorer {

  /**
   * The scorer that a configuration file describes: {@link PieceScorer} or {@link WeightScorer} by
   * the model it names, {@link Scorer} if it names none.
   *
   * @param watchlist the one of the index that gives the matches
   */
  static NameScorer load(Path json, Watchlist watchlist) {
    JsonNode model = ScorerConfig.parse(json, ScorerConfig.read(json)).path("model");
    if (model.isMissingNode()) {
      return new Scorer(ScorerConfig.load(json), watchlist);
    }
    return model.asText().equals(PieceConfig.MODEL)
        ? new PieceScorer(PieceConfig.load(json), watchlist)
        : new WeightScorer(WeightConfig.load(json), watchlist);
  }

  /**
   * What an alert for the name can say, each with a score; 0 is not suspicious. V1 and v2 rate
   * every match and nothing else. v3 gives at most one, that of the best match or, for a name
   * without one that counts, one without a match.
   */
  List<ScoredMatch> rate(NormalizedName n, List<Match> matches);

  /** Alerts with a lower score are not stored. */
  double scoreFloor();

  /** Identifies the configuration with its word lists and the rules, in hex. */
  String sha256();

  /** The score of a name: the highest one it is rated with, or 0 without any. */
  default double score(NormalizedName n, List<Match> matches) {
    double highest = 0;
    for (ScoredMatch s : rate(n, matches)) {
      highest = Math.max(highest, s.score());
    }
    return highest;
  }
}
