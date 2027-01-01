package firstcert.app.coord;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/** A {@link UnitScope} without preview APIs. */
final class ExecutorUnitScope implements UnitScope {
  private final ExecutorService threads;
  private final CompletionService<Object> tasks;
  private int running;

  ExecutorUnitScope(ThreadFactory threads) {
    this.threads = Executors.newThreadPerTaskExecutor(threads);
    this.tasks = new ExecutorCompletionService<>(this.threads);
  }

  @Override
  public void fork(Callable<?> task) {
    var _ = tasks.submit(task::call);
    running++;
  }

  @Override
  public void join() throws InterruptedException, ExecutionException {
    try {
      for (; running > 0; running--) {
        var _ = tasks.take().get(); // in the order in which they end
      }
    } catch (ExecutionException e) {
      threads.shutdownNow();
      throw e;
    }
  }

  @Override
  public void close() {
    if (!threads.isShutdown()) { // a second interrupt would break off what tasks do at their end
      threads.shutdownNow();
    }
    threads.close();
  }
}
