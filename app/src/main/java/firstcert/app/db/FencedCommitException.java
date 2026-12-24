package firstcert.app.db;

/**
 * A work unit is no longer at the lease epoch and progress that this process expected, so another
 * process works on it. Nothing was written; the caller must drop the unit.
 */
public final class FencedCommitException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public FencedCommitException(WorkUnit unit, long expectedDoneUpto) {
    super(
        "unit "
            + unit.unitId()
            + " is not at epoch "
            + unit.epoch()
            + " with done_upto "
            + expectedDoneUpto);
  }
}
