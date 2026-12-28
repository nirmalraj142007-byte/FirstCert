package firstcert.app.eval;

import firstcert.core.score.RankWeight;
import java.util.List;
import java.util.Map;

/** The rule of amendment 2 for the rank weight. Fixed before any recall was computed. */
public final class VariantChoice {
  /** 500 domains a day are 125 in the six hours of the dev slice. */
  public static final int DOMAINS = 125;

  static final int MIN_POSITIVES = 30;
  static final int MIN_GAIN = 3;

  private VariantChoice() {}

  /** Positives among the first {@link #DOMAINS} domains, and those of them outside CERT Polska. */
  public record Hits(int all, int outsideCertPolska) {}

  /**
   * V1, unless V0 or V2 finds at least three more positives and not fewer outside CERT Polska. If
   * both do, the one with more; if equal, V2.
   *
   * @param positives how many there are to find
   */
  public static RankWeight choose(Map<RankWeight, Hits> hits, int positives) {
    if (positives < MIN_POSITIVES) {
      return RankWeight.V1;
    }
    Hits v1 = hitsOf(hits, RankWeight.V1);
    RankWeight chosen = RankWeight.V1;
    int most = v1.all() + MIN_GAIN;
    // V2 first: V0 must then find more than V2 to replace it.
    for (RankWeight w : List.of(RankWeight.V2, RankWeight.V0)) {
      Hits h = hitsOf(hits, w);
      if (h.all() >= most && h.outsideCertPolska() >= v1.outsideCertPolska()) {
        chosen = w;
        most = h.all() + 1;
      }
    }
    return chosen;
  }

  private static Hits hitsOf(Map<RankWeight, Hits> hits, RankWeight w) {
    Hits h = hits.get(w);
    if (h == null) {
      throw new IllegalArgumentException("no result for " + w);
    }
    return h;
  }
}
