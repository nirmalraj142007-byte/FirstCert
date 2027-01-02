package firstcert.app.eval;

import firstcert.app.pipeline.AlertCandidate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * One place per registrable domain, by its best score. Equal scores are ordered by a hash of the
 * domain, which favours no detector (docs/eval_rules.md).
 */
public final class DomainRanking {
  private DomainRanking() {}

  /**
   * A domain's place; the smaller one is the better one.
   *
   * @param score in the precision of the database, so that both give the same order
   * @param hash in lowercase hex, which has the order of the unsigned bytes
   */
  public record Place(float score, String hash) implements Comparable<Place> {
    /** Comes before the domain in the hash. Fixed by amendment 2: never change it. */
    public static final String TIE_BREAK = "firstcert-tie-break-v1:";

    public static Place of(String domain, double score) {
      return new Place((float) score, tieBreak(domain));
    }

    @Override
    public int compareTo(Place other) {
      int byScore = Float.compare(other.score, score);
      return byScore != 0 ? byScore : hash.compareTo(other.hash);
    }
  }

  /** The best alert of each registrable domain, the first place first. */
  public static List<AlertCandidate> rank(Collection<AlertCandidate> alerts) {
    Map<String, AlertCandidate> best = new HashMap<>();
    for (AlertCandidate a : alerts) {
      best.merge(a.registrable(), a, (x, y) -> TopAlerts.BEST_FIRST.compare(x, y) <= 0 ? x : y);
    }
    record Ranked(Place place, AlertCandidate alert) {}
    return best.values().stream()
        .map(a -> new Ranked(Place.of(a.registrable(), a.score()), a))
        .sorted(Comparator.comparing(Ranked::place))
        .map(Ranked::alert)
        .toList();
  }

  static String tieBreak(String domain) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest((Place.TIE_BREAK + domain).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
