package firstcert.app.db;

/** The database could not do what was asked. */
public final class DbException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** What went wrong. */
  public enum Reason {
    /** No connection, or the migration failed. */
    CANNOT_OPEN,
    /** A statement or commit failed; its transaction was rolled back. */
    TRANSACTION_FAILED,
    /** A stored row contradicts the request. */
    CONFLICTING_ROW
  }

  private final Reason reason;

  public DbException(Reason reason, String message) {
    super(reason + ": " + message);
    this.reason = reason;
  }

  public DbException(Reason reason, String message, Throwable cause) {
    super(reason + ": " + message, cause);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
