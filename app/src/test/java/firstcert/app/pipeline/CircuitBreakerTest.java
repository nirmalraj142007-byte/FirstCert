package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.pipeline.CircuitBreaker.Permit;
import firstcert.app.pipeline.CircuitBreaker.State;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {
  private final FakeTicker ticker = new FakeTicker();
  private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
  private final CircuitBreaker breaker =
      new CircuitBreaker(ticker, Metrics.breakerOpened(metrics, "log"));

  private Permit permit() {
    return breaker.tryAcquire().orElseThrow();
  }

  private void fail(int times) {
    for (int i = 0; i < times; i++) {
      breaker.failure(permit());
    }
  }

  private double opened() {
    return metrics.get("breaker_open_total").tag("log", "log").counter().count();
  }

  @Test
  void onlyTenFailuresInARowOpenIt() {
    fail(9);
    breaker.success(permit());
    fail(9);
    assertEquals(State.CLOSED, breaker.state());
    fail(1);
    assertEquals(State.OPEN, breaker.state());
    assertEquals(1, opened());
  }

  @Test
  void anOpenBreakerLetsNothingThroughForSixtySeconds() {
    fail(10);
    ticker.pass(Duration.ofSeconds(60).minusNanos(1));
    assertTrue(breaker.tryAcquire().isEmpty());
    ticker.pass(Duration.ofNanos(1));
    Permit probe = permit();
    assertEquals(State.HALF_OPEN, breaker.state());
    assertTrue(breaker.tryAcquire().isEmpty(), "a second probe");

    breaker.success(probe);
    assertEquals(State.CLOSED, breaker.state());
    fail(9); // counted from 0 again
    assertEquals(State.CLOSED, breaker.state());
  }

  @Test
  void aFailedProbeOpensItAgain() {
    fail(10);
    ticker.pass(Duration.ofSeconds(60));
    breaker.failure(permit());
    assertEquals(State.OPEN, breaker.state());
    ticker.pass(Duration.ofSeconds(59));
    assertTrue(breaker.tryAcquire().isEmpty());
    ticker.pass(Duration.ofSeconds(1));
    breaker.success(permit());
    assertEquals(State.CLOSED, breaker.state());
    assertEquals(2, opened());
  }

  @Test
  void aProbeThatWasGivenUpMakesRoomForAnother() {
    fail(10);
    ticker.pass(Duration.ofSeconds(60));
    breaker.abandoned(permit());
    assertEquals(State.HALF_OPEN, breaker.state());
    breaker.success(permit());
    assertEquals(State.CLOSED, breaker.state());
  }

  /** Requests that were on their way when it opened end much later. */
  @Test
  void lateAnswersOfOlderRequestsChangeNothing() {
    List<Permit> old = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      old.add(permit());
    }
    old.subList(0, 10).forEach(breaker::failure);
    old.subList(10, 15).forEach(breaker::failure);
    old.subList(15, 20).forEach(breaker::success);
    assertEquals(State.OPEN, breaker.state());
    assertEquals(1, opened());
    ticker.pass(Duration.ofSeconds(60));
    Permit probe = permit();
    old.subList(20, 25).forEach(breaker::failure);
    old.subList(25, 30).forEach(breaker::abandoned);
    assertEquals(State.HALF_OPEN, breaker.state());
    assertTrue(breaker.tryAcquire().isEmpty());
    breaker.success(probe);
    assertEquals(State.CLOSED, breaker.state());
  }
}
