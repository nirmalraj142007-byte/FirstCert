package firstcert.app.coord;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.StructuredTaskScope.Joiner;
import java.util.concurrent.ThreadFactory;

/** A {@link UnitScope} on the preview API of Java 25. The only class that uses it. */
final class StructuredUnitScope implements UnitScope {
  private final StructuredTaskScope<Object, Void> scope;

  StructuredUnitScope(ThreadFactory threads) {
    // This joiner cancels the scope, that is interrupts the other tasks, at the first failure.
    this.scope =
        StructuredTaskScope.open(
            Joiner.awaitAllSuccessfulOrThrow(), config -> config.withThreadFactory(threads));
  }

  @Override
  public void fork(Callable<?> task) {
    var _ = scope.fork(task);
  }

  @Override
  public void join() throws InterruptedException, ExecutionException {
    try {
      scope.join();
    } catch (StructuredTaskScope.FailedException e) {
      throw new ExecutionException(e.getCause());
    }
  }

  @Override
  public void close() {
    scope.close();
  }
}
