package firstcert.app.pipeline;

import firstcert.core.match.Match;
import java.util.Comparator;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One brand found in one name of one log entry, or a name that is suspicious without a brand.
 *
 * @param leafHash RFC 6962 leaf hash of the entry
 * @param ctTimeMillis when the log saw the certificate
 * @param name the name in lowercase punycode, without a wildcard label
 * @param skeleton what the name looks like; the match positions refer to its labels
 * @param registrable the registrable domain of the name
 * @param match null without a brand
 * @param score from {@link firstcert.core.score.NameScorer}, also if it is below the floor
 */
@SuppressWarnings("ArrayRecordComponent") // equals() compares the leaf hash by identity
public record AlertCandidate(
    String log,
    long entryIndex,
    byte[] leafHash,
    long ctTimeMillis,
    String name,
    String skeleton,
    String registrable,
    @Nullable Match match,
    double score) {

  /** What {@code alerts.brand_id} has for a name without a brand; NULL would not be unique. */
  public static final int NO_BRAND = -1;

  private static final Comparator<Match> MATCH_ORDER =
      Comparator.comparingInt(Match::labelIndex)
          .thenComparingInt(Match::start)
          .thenComparingInt(Match::end)
          .thenComparingInt(Match::brandId)
          .thenComparing(Match::type);

  /** A total order of the alerts of one log. */
  public static final Comparator<AlertCandidate> ORDER =
      Comparator.comparing(AlertCandidate::log)
          .thenComparingLong(AlertCandidate::entryIndex)
          .thenComparing(AlertCandidate::name)
          .thenComparing(AlertCandidate::match, Comparator.nullsLast(MATCH_ORDER));

  /** The brand's id in the watchlist, or {@link #NO_BRAND}. */
  public int brandId() {
    return match == null ? NO_BRAND : match.brandId();
  }

  /** The match of an alert that must have one. */
  public Match requireMatch() {
    return Objects.requireNonNull(match, "an alert without a brand");
  }

  /** Offset of the first matched character in the whole skeleton. Only with a match. */
  public int spanStart() {
    return labelOffset(requireMatch()) + requireMatch().start();
  }

  /** Offset one past the last matched character in the whole skeleton. Only with a match. */
  public int spanEnd() {
    return labelOffset(requireMatch()) + requireMatch().end();
  }

  private int labelOffset(Match match) {
    int offset = 0;
    for (int i = 0; i < match.labelIndex(); i++) {
      offset = skeleton.indexOf('.', offset) + 1;
    }
    return offset;
  }
}
