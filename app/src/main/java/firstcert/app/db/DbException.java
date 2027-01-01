package firstcert.app.db;

/** The database could not do what was asked. */
public final class DbException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** What went wrong. */
  public enum Reason {
    /** No connection, or the migration failed. */
    CANNOT_OPEN,
    /** There was no connection or a statement failed; nothing of the transaction is stored. */
    TRANSACTION_FAILED,
    /** The commit failed, for example with the connection: everything is stored, or nothing. */
    COMMIT_UNKNOWN,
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
