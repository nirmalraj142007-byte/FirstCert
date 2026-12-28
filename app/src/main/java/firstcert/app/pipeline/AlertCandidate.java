package firstcert.app.pipeline;

import firstcert.core.match.Match;
import java.util.Comparator;

/**
 * One brand found in one name of one log entry.
 *
 * @param leafHash RFC 6962 leaf hash of the entry
 * @param ctTimeMillis when the log saw the certificate
 * @param name the name in lowercase punycode, without a wildcard label
 * @param skeleton what the name looks like; the match positions refer to its labels
 * @param registrable the registrable domain of the name
 * @param score from {@link firstcert.core.score.Scorer}, also if it is below the floor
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
    Match match,
    double score) {

  /** A total order of the alerts of one log. */
  public static final Comparator<AlertCandidate> ORDER =
      Comparator.comparing(AlertCandidate::log)
          .thenComparingLong(AlertCandidate::entryIndex)
          .thenComparing(AlertCandidate::name)
          .thenComparingInt(a -> a.match().labelIndex())
          .thenComparingInt(a -> a.match().start())
          .thenComparingInt(a -> a.match().end())
          .thenComparingInt(a -> a.match().brandId())
          .thenComparing(a -> a.match().type());

  /** Offset of the first matched character in the whole skeleton. */
  public int spanStart() {
    return labelOffset() + match.start();
  }

  /** Offset one past the last matched character in the whole skeleton. */
  public int spanEnd() {
    return labelOffset() + match.end();
  }

  private int labelOffset() {
    int offset = 0;
    for (int i = 0; i < match.labelIndex(); i++) {
      offset = skeleton.indexOf('.', offset) + 1;
    }
    return offset;
  }
}
