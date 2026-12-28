package firstcert.app.eval;

/** The evaluation must not run, because the frozen state cannot be proved. */
public final class NotFrozenException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Exit code of a command that fails with this exception. */
  public static final int EXIT_CODE = 3;

  NotFrozenException(String message) {
    super(message);
  }
}
