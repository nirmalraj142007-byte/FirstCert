package firstcert.core.score;

/** The scorer's configuration cannot be used. */
public final class ScorerConfigException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** What is wrong. */
  public enum Reason {
    /** The JSON file is not valid, or a number is missing or out of range. */
    MALFORMED_CONFIG,
    /** A line of the keywords file is not a lowercase word. */
    MALFORMED_KEYWORDS
  }

  private final Reason reason;

  ScorerConfigException(Reason reason, String message) {
    super(reason + ": " + message);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
