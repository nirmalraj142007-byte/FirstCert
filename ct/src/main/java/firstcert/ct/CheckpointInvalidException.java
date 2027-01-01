package firstcert.ct;

/** A well-formed checkpoint that the log has not signed. Nothing in it may be used. */
public final class CheckpointInvalidException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Why the checkpoint is refused. */
  public enum Reason {
    /** The first line is not the submission prefix of the log. */
    WRONG_ORIGIN,
    /**
     * More than three lines of text, which static-ct-api forbids: the signature does not cover
     * them.
     */
    EXTENSION_LINES,
    /** The key of the log list is unusable or does not belong to the log's id. */
    BAD_KEY,
    /** No signature line has the log's name and key id. */
    NO_LOG_SIGNATURE,
    /** The signature is not an RFC6962NoteSignature for this kind of key. */
    SIGNATURE_FORMAT,
    /** The log's key has not signed this tree size, root and timestamp. */
    BAD_SIGNATURE
  }

  private final Reason reason;

  CheckpointInvalidException(Reason reason, String message) {
    super(reason + ": " + message);
    this.reason = reason;
  }

  CheckpointInvalidException(Reason reason, String message, Throwable cause) {
    super(reason + ": " + message, cause);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
