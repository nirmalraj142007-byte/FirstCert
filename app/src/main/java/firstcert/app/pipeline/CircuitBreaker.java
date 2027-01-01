package firstcert.app.pipeline;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import io.micrometer.core.instrument.Counter;
import java.time.Duration;
import java.util.Optional;

/**
 * Keeps requests away from a log that does not answer. After 10 failures in a row it is open and
 * lets nothing through for 60 seconds. Then one request may go as a probe: if it succeeds the
 * breaker is closed again, if it fails the next 60 seconds begin.
 *
 * <p>It never waits and decides nothing about attempts: that is up to {@link LogAccess}.
 * Thread-safe.
 */
public final class CircuitBreaker {
  static final int FAILURES = 10;
  static final Duration OPEN_FOR = Duration.ofSeconds(60);

  /** What the breaker does with the next request. */
  public enum State {
    CLOSED,
    OPEN,
    /** A probe may go or is on its way. */
    HALF_OPEN
  }

  /**
   * Allows one request, whose end must be reported once. One from before the last change of state
   * changes nothing any more.
   */
  public record Permit(long generation) {}

  private final Ticker ticker;
  private final Duration openFor;
  private final Counter opened;

  @GuardedBy("this")
  private State state = State.CLOSED;

  /** Goes up with every change of state. */
  @GuardedBy("this")
  private long generation;

  @GuardedBy("this")
  private int failures;

  @GuardedBy("this")
  private long openUntil;

  @GuardedBy("this")
  private boolean probing;

  /**
   * @param opened counts how often it opens
   */
  public CircuitBreaker(Ticker ticker, Counter opened) {
    this(ticker, OPEN_FOR, opened);
  }

  CircuitBreaker(Ticker ticker, Duration openFor, Counter opened) {
    this.ticker = ticker;
    this.openFor = openFor;
    this.opened = opened;
  }

  /** Empty if no request may be sent now. */
  public synchronized Optional<Permit> tryAcquire() {
    if (state == State.OPEN && ticker.nanoTime() - openUntil >= 0) {
      change(State.HALF_OPEN);
    }
    if (state == State.OPEN || (state == State.HALF_OPEN && probing)) {
      return Optional.empty();
    }
    probing = state == State.HALF_OPEN;
    return Optional.of(new Permit(generation));
  }

  /** The log has answered. */
  public synchronized void success(Permit p) {
    if (p.generation() != generation) {
      return;
    }
    failures = 0;
    if (state == State.HALF_OPEN) {
      change(State.CLOSED);
    }
  }

  /** The log has not answered, or not with anything of use. */
  public synchronized void failure(Permit p) {
    if (p.generation() != generation) {
      return;
    }
    failures++;
    if (state == State.HALF_OPEN || failures >= FAILURES) {
      openUntil = ticker.nanoTime() + openFor.toNanos();
      opened.increment();
      change(State.OPEN);
    }
  }

  /** The request was given up for a reason that says nothing about the log. */
  public synchronized void abandoned(Permit p) {
    if (p.generation() == generation) {
      probing = false;
    }
  }

  public synchronized State state() {
    return state;
  }

  @GuardedBy("this")
  private void change(State next) {
    state = next;
    generation++;
    failures = 0;
    probing = false;
  }
}
