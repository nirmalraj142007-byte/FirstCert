package firstcert.app.coord;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadFactory;

/**
 * Tasks that belong together: they end together, and none outlives the scope. The first one that
 * fails interrupts the others.
 *
 * <p>Only the thread that opened a scope may use it, because Java 25 allows no other thread to
 * fork, join or close. So there is no method to cancel it. Whoever wants to end it from another
 * thread, as the heartbeat that finds the lease lost, lets one of the tasks fail.
 *
 * <p>There is no deadline either: heartbeats extend a lease, so its first expiry says nothing about
 * how long a unit may take. {@link Heartbeater} decides when a unit is given up.
 */
public interface UnitScope extends AutoCloseable {
  /** The implementations, chosen with {@code FC_SCOPE}. */
  enum Kind {
    /** {@link java.util.concurrent.StructuredTaskScope}, a preview API of Java 25. */
    STRUCTURED,
    /** An {@link java.util.concurrent.ExecutorService}, in case the preview API lets us down. */
    EXECUTOR;

    /**
     * Opens a scope for the current thread.
     *
     * @param threads makes the thread of each task
     */
    public UnitScope open(ThreadFactory threads) {
      return switch (this) {
        case STRUCTURED -> new StructuredUnitScope(threads);
        case EXECUTOR -> new ExecutorUnitScope(threads);
      };
    }
  }

  /** Starts a task. Its result is not used. After a failure it may not run at all. */
  void fork(Callable<?> task);

  /**
   * Waits until every task has succeeded or one has failed. Must be called once, after the last
   * fork.
   *
   * @throws ExecutionException with the first failure as its cause
   */
  void join() throws InterruptedException, ExecutionException;

  /**
   * Interrupts the tasks that are still running and waits until they have ended, however long that
   * takes. So a task must obey interrupts.
   */
  @Override
  void close();
}
