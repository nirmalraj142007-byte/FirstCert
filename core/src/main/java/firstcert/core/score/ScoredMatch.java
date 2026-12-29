package firstcert.core.score;

import firstcert.core.match.Match;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The score of a name for one of its matches.
 *
 * @param match null if the name was scored without a brand
 */
public record ScoredMatch(@Nullable Match match, double score) {

  /** Each match with its score, in their order. */
  static List<ScoredMatch> each(List<Match> matches, double[] scores) {
    List<ScoredMatch> out = new ArrayList<>(scores.length);
    for (int i = 0; i < scores.length; i++) {
      out.add(new ScoredMatch(matches.get(i), scores[i]));
    }
    return out;
  }
}
