package firstcert.core.match;

/** An index file is damaged or not an index file. */
public final class IndexCorruptException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Why. */
  public enum Reason {
    /** The file does not start with "FCIX". */
    BAD_MAGIC,
    /** Another format version. */
    BAD_VERSION,
    /** The file is complete but its bytes changed. */
    BAD_CRC,
    /** The end of the file is missing. */
    TRUNCATED
  }

  private final Reason reason;

  IndexCorruptException(Reason reason, String message) {
    super(reason + ": " + message);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
