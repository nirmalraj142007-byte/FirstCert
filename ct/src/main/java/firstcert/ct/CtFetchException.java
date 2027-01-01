package firstcert.ct;

/** A failed fetch from a tiled log; the reason says which kind. */
public class CtFetchException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Why a fetch failed. */
  public enum Reason {
    /** 404: the tile or checkpoint does not exist (yet). */
    NOT_FOUND,
    /** 429, 5xx, timeout or connection failure: try again later. */
    UNAVAILABLE,
    /** The log has given no answer for so long that nobody waits for it any more. */
    OUTAGE,
    /** 403: the log refuses to answer, or it does not have the file. */
    FORBIDDEN,
    /** The body is over the size cap (R10). */
    TOO_LARGE,
    /** Any other HTTP status, including redirects (tlog-tiles forbids them). */
    UNEXPECTED_STATUS,
    /** The body could not be read or decompressed. */
    BAD_BODY,
    /** The tile holds more or fewer entries than requested. */
    WRONG_ENTRY_COUNT
  }

  private final Reason reason;

  public CtFetchException(Reason reason, String message) {
    super(reason + ": " + message);
    this.reason = reason;
  }

  public CtFetchException(Reason reason, String message, Throwable cause) {
    super(reason + ": " + message, cause);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
