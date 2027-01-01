package firstcert.app.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.config.Config;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Both implementations must behave the same. */
@Timeout(30)
class UnitScopeTest {
  private static final ThreadFactory VIRTUAL = Thread.ofVirtual().factory();
  private static final ThreadFactory PLATFORM = Thread.ofPlatform().factory();

  private final AtomicInteger ended = new AtomicInteger();

  /** Runs until it is interrupted, and takes a while to end. */
  private Void untilInterrupted() throws InterruptedException {
    try {
      new CountDownLatch(1).await();
      return null;
    } catch (InterruptedException e) {
      Thread.sleep(100);
      ended.incrementAndGet();
      throw e;
    }
  }

  @ParameterizedTest
  @EnumSource
  void joinWaitsForAllTasks(UnitScope.Kind kind) throws Exception {
    for (ThreadFactory threads : new ThreadFactory[] {VIRTUAL, PLATFORM}) {
      ended.set(0);
      try (UnitScope scope = kind.open(threads)) {
        for (int i = 0; i < 20; i++) {
          int millis = i;
          scope.fork(() -> {
            Thread.sleep(millis);
            return ended.incrementAndGet();
          });
        }
        scope.join();
        assertEquals(20, ended.get());
      }
    }
  }

  @ParameterizedTest
  @EnumSource
  void theFirstFailureEndsTheOthersAndIsReported(UnitScope.Kind kind) throws Exception {
    IllegalStateException first = new IllegalStateException("first");
    UnitScope scope = kind.open(VIRTUAL);
    try (scope) {
      scope.fork(this::untilInterrupted);
      scope.fork(this::untilInterrupted);
      scope.fork(() -> {
        Thread.sleep(50);
        throw first;
      });
      assertSame(first, assertThrows(ExecutionException.class, scope::join).getCause());
      Thread.sleep(30); // the tasks are ending now, and close must not interrupt them once more
    }
    assertEquals(2, ended.get(), "close must wait for the tasks to end");
  }

  /** How a lease that another thread finds lost ends a unit. */
  @ParameterizedTest
  @EnumSource
  void aTaskThatWaitsForASignalLetsAnotherThreadEndTheScope(UnitScope.Kind kind) throws Exception {
    CompletableFuture<Void> lost = new CompletableFuture<>();
    try (UnitScope scope = kind.open(VIRTUAL)) {
      scope.fork(lost::get);
      scope.fork(this::untilInterrupted);
      Thread.ofPlatform()
          .start(() -> lost.completeExceptionally(new IllegalStateException("lease lost")));
      assertThrows(ExecutionException.class, scope::join);
    }
    assertEquals(1, ended.get());
  }

  @ParameterizedTest
  @EnumSource
  void anInterruptOfTheOwnerEndsTheTasks(UnitScope.Kind kind) throws Exception {
    AtomicBoolean interrupted = new AtomicBoolean();
    CountDownLatch started = new CountDownLatch(1);
    Thread owner =
        Thread.ofPlatform()
            .start(() -> {
              try (UnitScope scope = kind.open(VIRTUAL)) {
                scope.fork(this::untilInterrupted);
                started.countDown();
                scope.join();
              } catch (InterruptedException e) {
                interrupted.set(true);
              } catch (ExecutionException e) {
                throw new IllegalStateException(e);
              }
            });
    started.await();
    owner.interrupt();
    owner.join();
    assertTrue(interrupted.get());
    assertEquals(1, ended.get());
    assertFalse(owner.isAlive());
  }

  @Test
  void theEnvironmentChoosesTheImplementation() {
    assertEquals(UnitScope.Kind.STRUCTURED, Config.fromEnv(Map.of()).scope());
    assertEquals(UnitScope.Kind.EXECUTOR, Config.fromEnv(Map.of("FC_SCOPE", "executor")).scope());
    assertThrows(
        IllegalArgumentException.class, () -> Config.fromEnv(Map.of("FC_SCOPE", "threads")));
  }
}
