package firstcert.app.pipeline;

import firstcert.ct.LogUnavailableException;
import io.micrometer.core.instrument.Counter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tries something again after a failure that may go away: at most 8 times, with a random wait
 * between 0 and 200 ms, 400 ms, 800 ms, ... 30 s before each new attempt ("full jitter", so that
 * many clients do not come back at the same moment). If a log asks for a longer wait with
 * Retry-After, it gets that, up to 10 minutes. Thread-safe.
 */
public final class RetryPolicy {
  public static final int MAX_ATTEMPTS = 8;
  static final Duration BASE = Duration.ofMillis(200);
  static final Duration CAP = Duration.ofSeconds(30);
  static final Duration MAX_RETRY_AFTER = Duration.ofMinutes(10);

  private static final Logger LOG = LoggerFactory.getLogger(RetryPolicy.class);

  private final Ticker ticker;
  private final RandomGenerator random;
  private final Counter retries;

  /**
   * @param random must be thread-safe if the policy is used by several threads
   * @param retries counts the new attempts
   */
  public RetryPolicy(Ticker ticker, RandomGenerator random, Counter retries) {
    this.ticker = ticker;
    this.random = random;
    this.retries = retries;
  }

  /** For transactions. */
  public static RetryPolicy forDatabase() {
    return new RetryPolicy(
        Ticker.SYSTEM, LogAccess.THREAD_LOCAL_RANDOM, Metrics.retries(Metrics.PROCESS, "database"));
  }

  /**
   * Calls {@code op} until it succeeds, fails for good or has failed 8 times; then its last
   * exception is thrown. An interrupt ends the waiting, also with that exception.
   *
   * @param op throws unchecked exceptions; others are wrapped
   * @param retryable whether a new attempt makes sense after this failure
   */
  public <T> T call(Callable<T> op, Predicate<Throwable> retryable) {
    for (int attempt = 1; ; attempt++) {
      try {
        return op.call();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted", e);
      } catch (Exception e) {
        if (attempt == MAX_ATTEMPTS
            || Thread.currentThread().isInterrupted()
            || !retryable.test(e)) {
          throw unchecked(e);
        }
        Duration wait = waitAfter(e, attempt);
        LOG.info("attempt {} failed, next in {} ms: {}", attempt, wait.toMillis(), e.toString());
        try {
          ticker.sleepUntil(ticker.nanoTime() + wait.toNanos());
        } catch (InterruptedException interrupt) {
          Thread.currentThread().interrupt();
          e.addSuppressed(interrupt);
          throw unchecked(e);
        }
        retries.increment();
      }
    }
  }

  private Duration waitAfter(Exception e, int attempt) {
    long most = Math.min(CAP.toNanos(), BASE.toNanos() << (attempt - 1));
    Duration wait = Duration.ofNanos(random.nextLong(most + 1));
    Duration asked = retryAfter(e);
    return asked.compareTo(wait) > 0 ? asked : wait;
  }

  /** How long the log wants to be left alone, or zero. */
  static Duration retryAfter(Throwable e) {
    Duration asked =
        e instanceof LogUnavailableException u
            ? u.retryAfter().orElse(Duration.ZERO)
            : Duration.ZERO;
    return asked.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : asked;
  }

  private static RuntimeException unchecked(Exception e) {
    return switch (e) {
      case RuntimeException r -> r;
      case IOException io -> new UncheckedIOException(io);
      default -> new IllegalStateException(e);
    };
  }
}
