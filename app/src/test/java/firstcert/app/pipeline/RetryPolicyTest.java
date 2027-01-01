package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.db.DbErrors;
import firstcert.app.db.DbException;
import firstcert.app.db.FencedCommitException;
import firstcert.ct.LogUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.random.RandomGenerator;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

class RetryPolicyTest {
  private final FakeTicker ticker = new FakeTicker();
  private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
  private int calls;

  private RetryPolicy policy(RandomGenerator random) {
    return new RetryPolicy(ticker, random, Metrics.retries(metrics, "test"));
  }

  private String failing(int times, RuntimeException e, RandomGenerator random) {
    return policy(random)
        .call(
            () -> {
              if (++calls <= times) {
                throw e;
              }
              return "ok";
            },
            x -> true);
  }

  /** The upper limits of the seven waits between eight attempts. */
  @Property(tries = 200)
  void everyWaitIsRandomWithinItsLimit(@ForAll long seed) {
    ticker.sleeps.clear();
    calls = 0;
    RuntimeException e = new IllegalStateException("down");
    assertSame(
        e,
        assertThrows(
            IllegalStateException.class, () -> failing(Integer.MAX_VALUE, e, new Random(seed))));
    assertEquals(8, calls);
    List<Integer> limits = List.of(200, 400, 800, 1_600, 3_200, 6_400, 12_800);
    assertEquals(limits.size(), ticker.sleeps.size());
    for (int i = 0; i < limits.size(); i++) {
      assertTrue(ticker.sleeps.get(i).toMillis() <= limits.get(i), ticker.sleeps.toString());
    }
    assertTrue(ticker.sleeps.stream().distinct().count() > 1, "no jitter");
  }

  @Example
  void itEndsWithTheFirstSuccess() {
    assertEquals("ok", failing(3, new IllegalStateException("down"), new Random(1)));
    assertEquals(4, calls);
    assertEquals(3, ticker.sleeps.size());
    assertEquals(3, metrics.get("retries").tag("target", "test").counter().count());
  }

  @Example
  void retryAfterCountsWhenItIsLongerButNotForEver() {
    for (Duration asked : List.of(Duration.ofSeconds(90), Duration.ofDays(2), Duration.ZERO)) {
      calls = 0;
      ticker.sleeps.clear();
      failing(1, new LogUnavailableException(429, Optional.of(asked), "x"), new Random(1));
      Duration waited = ticker.sleeps.getFirst();
      if (asked.isZero()) {
        assertTrue(waited.toMillis() <= 200, waited.toString());
      } else {
        assertEquals(asked.toDays() > 0 ? Duration.ofMinutes(10) : asked, waited);
      }
    }
  }

  @Example
  void whatCannotGoAwayIsNotTriedAgain() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            policy(new Random(1))
                .call(
                    () -> {
                      calls++;
                      throw new IllegalArgumentException("no");
                    },
                    IllegalStateException.class::isInstance));
    assertEquals(1, calls);
    assertEquals(List.of(), ticker.sleeps);
  }

  @Example
  void aCheckedExceptionIsWrapped() {
    UncheckedIOException e =
        assertThrows(
            UncheckedIOException.class,
            () ->
                policy(new Random(1))
                    .call(
                        () -> {
                          throw new IOException("disk");
                        },
                        x -> false));
    assertInstanceOf(IOException.class, e.getCause());
  }

  /** As in a commit: even if the connection broke in the same transaction. */
  @Example
  void aFencedCommitIsNeverTriedAgain() {
    FencedCommitException fenced = new FencedCommitException(1, 1);
    fenced.addSuppressed(new SQLException("gone", "08006"));
    assertSame(
        fenced,
        assertThrows(
            FencedCommitException.class,
            () ->
                policy(new Random(1))
                    .call(
                        () -> {
                          calls++;
                          throw fenced;
                        },
                        DbErrors::isTransient)));
    assertEquals(1, calls);
  }

  @Example
  void databaseErrorsAreJudgedByTheirState() {
    for (String state :
        List.of(
            "08000", "08003", "08006", "57P01", "57P02", "57P03", "40001", "40P01", "53300",
            "57014")) {
      assertTrue(DbErrors.isTransient(failed(new SQLException("x", state))), state);
    }
    for (String state : List.of("23505", "23514", "42P01", "22001", "53100", "28P01")) {
      assertTrue(!DbErrors.isTransient(failed(new SQLException("x", state))), state);
    }
    assertTrue(!DbErrors.isTransient(failed(new SQLException("no state"))));
    // What the pool throws when it has no connection.
    assertTrue(DbErrors.isTransient(failed(new SQLTransientConnectionException("timeout"))));
    assertTrue(!DbErrors.isTransient(new IllegalStateException("x")));
  }

  private static DbException failed(SQLException e) {
    return new DbException(DbException.Reason.TRANSACTION_FAILED, "test", e);
  }
}
