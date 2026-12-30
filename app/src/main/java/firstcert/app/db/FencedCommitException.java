package firstcert.app.db;

/**
 * A work unit no longer has the lease epoch and progress that this process expected, so another
 * process works on it. Nothing was written; the caller must drop the unit and never try again.
 */
public final class FencedCommitException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public FencedCommitException(long unitId, long epoch) {
    super("unit " + unitId + " is not at epoch " + epoch + " with the expected progress any more");
  }
}
