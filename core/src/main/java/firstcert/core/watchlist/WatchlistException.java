package firstcert.core.watchlist;

/** A watchlist or its Tranco list cannot be used. */
public final class WatchlistException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Why. */
  public enum Reason {
    /** The watchlist JSON lacks a field or holds an invalid value. */
    MALFORMED_WATCHLIST,
    /** A line of the Tranco CSV is not {@code rank,domain}. */
    MALFORMED_TRANCO,
    /** The Tranco list file is not there. */
    TRANCO_MISSING,
    /** The Tranco list file is not the one the watchlist was built from. */
    TRANCO_MISMATCH
  }

  private final Reason reason;

  WatchlistException(Reason reason, String message) {
    super(reason + ": " + message);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
