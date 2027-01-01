package firstcert.app.db;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Which database errors may be gone at the next attempt. Decided by the SQL state, because pgjdbc
 * throws the same class for nearly all of them.
 */
public final class DbErrors {
  private static final Set<String> TRANSIENT =
      Set.of(
          "57P01", // admin_shutdown
          "57P02", // crash_shutdown
          "57P03", // cannot_connect_now: starting up or shutting down
          "40001", // serialization_failure
          "40P01", // deadlock_detected
          "53300", // too_many_connections
          "57014"); // query_canceled, here by our own query timeout

  private DbErrors() {}

  /**
   * Whether the failure is, or was caused by, a lost connection, a restart, a conflict with another
   * transaction or a timeout. Never for a {@link FencedCommitException}.
   */
  public static boolean isTransient(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof FencedCommitException) {
        return false;
      }
      if (t instanceof SQLException e && isTransient(e)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isTransient(SQLException e) {
    // The pool found no connection in time; the state is that of the last attempt, or null.
    return e instanceof SQLTransientConnectionException || isTransientState(e.getSQLState());
  }

  private static boolean isTransientState(@Nullable String state) {
    return state != null && (state.startsWith("08") || TRANSIENT.contains(state));
  }
}
