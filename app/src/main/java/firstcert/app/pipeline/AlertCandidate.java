package firstcert.app.pipeline;

import firstcert.core.match.Match;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What one detector reports about one name of one log entry: a brand found in it, or a name that is
 * suspicious without a brand.
 *
 * @param detector its id, see {@link firstcert.app.detect.Detectors}
 * @param leafHash RFC 6962 leaf hash of the entry
 * @param ctTimeMillis when the log saw the certificate
 * @param name the name in lowercase punycode, without a wildcard label
 * @param skeleton what the name looks like; the match positions refer to its labels
 * @param registrable the registrable domain of the name
 * @param match null without a brand
 * @param score by the detector's own scale; FirstCert also gives those below its floor
 */
@SuppressWarnings("ArrayRecordComponent") // equals() compares the leaf hash by identity
public record AlertCandidate(
    short detector,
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

  /** 9999-12-31T23:59:59.999Z. */
  private static final long MAX_MILLIS = 253_402_300_799_999L;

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
          .thenComparing(AlertCandidate::match, Comparator.nullsLast(MATCH_ORDER))
          .thenComparingInt(AlertCandidate::detector);

  /** An alert of FirstCert, detector 0. */
  public AlertCandidate(
      String log,
      long entryIndex,
      byte[] leafHash,
      long ctTimeMillis,
      String name,
      String skeleton,
      String registrable,
      @Nullable Match match,
      double score) {
    this(
        (short) 0,
        log,
        entryIndex,
        leafHash,
        ctTimeMillis,
        name,
        skeleton,
        registrable,
        match,
        score);
  }

  /**
   * Whether the database keeps an alert for every certificate, as for FirstCert. Of the other
   * detectors it keeps only the best one for each domain and day in a work unit, because they
   * report far more certificates.
   */
  public boolean isPerCertificate() {
    return detector == 0;
  }

  /** Null for a time that PostgreSQL cannot store; the log chooses the time freely. */
  public @Nullable OffsetDateTime ctTime() {
    return ctTimeMillis < 0 || ctTimeMillis > MAX_MILLIS
        ? null
        : Instant.ofEpochMilli(ctTimeMillis).atOffset(ZoneOffset.UTC);
  }

  /** The UTC day of {@link #ctTime}. */
  public @Nullable LocalDate ctDay() {
    OffsetDateTime time = ctTime();
    return time == null ? null : time.toLocalDate();
  }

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
