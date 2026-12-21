package firstcert.ct;

/** A checkpoint that does not follow the signed-note / tlog-checkpoint format. */
public final class MalformedCheckpointException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Why the checkpoint was rejected. */
  public enum Reason {
    FORMAT,
    TREE_SIZE,
    ROOT_HASH,
    SIGNATURE
  }

  private final Reason reason;

  public MalformedCheckpointException(Reason reason, String message) {
    super(reason + ": " + message);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
