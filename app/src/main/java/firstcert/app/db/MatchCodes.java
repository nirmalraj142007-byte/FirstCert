package firstcert.app.db;

import firstcert.core.match.MatchType;

/** How {@code alerts.match_type} stores a {@link MatchType} (see V2__alerts.sql). */
public final class MatchCodes {
  private MatchCodes() {}

  // The codes are stored: never change one.

  public static short code(MatchType type) {
    return switch (type) {
      case EXACT -> 1;
      case TYPO -> 2;
      case APPROX -> 3;
    };
  }

  /**
   * The match type of a stored code.
   *
   * @throws DbException if the stored code is none of them
   */
  public static MatchType type(short code) {
    return switch (code) {
      case 1 -> MatchType.EXACT;
      case 2 -> MatchType.TYPO;
      case 3 -> MatchType.APPROX;
      default -> throw new DbException(DbException.Reason.CONFLICTING_ROW, "match_type " + code);
    };
  }
}
