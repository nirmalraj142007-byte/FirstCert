package firstcert.ct;

import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asks another source again when a log is busy, unreachable or breaks off in the middle of a tile.
 * It waits as long as the log's Retry-After says, otherwise 1, 2, 4, ... up to 60 seconds, each
 * with up to 50% added at random. During that wait no other thread sends a new request either, so
 * that a busy log gets a pause from all of them. Other errors are passed on at once.
 */
public final class RetryingTileSource implements TileSource {
  private static final Logger LOG = LoggerFactory.getLogger(RetryingTileSource.class);
  private static final Duration MAX_WAIT = Duration.ofSeconds(60);
  private static final Duration MAX_RETRY_AFTER = Duration.ofMinutes(10);

  private final TileSource source;
  private final int attempts;
  private final Timer timer;

  /** No request before this time of {@link Timer#nanos}. */
  private final AtomicLong pauseUntil;

  /** The time; replaced in tests. */
  interface Timer {
    long nanos();

    void sleep(Duration d) throws InterruptedException;
  }

  private static final Timer REAL_TIME =
      new Timer() {
        @Override
        public long nanos() {
          return System.nanoTime();
        }

        @Override
        public void sleep(Duration d) throws InterruptedException {
          Thread.sleep(d);
        }
      };

  /**
   * Wraps a source.
   *
   * @param attempts how often a tile is asked for before its error is passed on
   */
  public RetryingTileSource(TileSource source, int attempts) {
    this(source, attempts, REAL_TIME);
  }

  RetryingTileSource(TileSource source, int attempts, Timer timer) {
    this.source = source;
    this.attempts = attempts;
    this.timer = timer;
    this.pauseUntil = new AtomicLong(timer.nanos());
  }

  @Override
  public DecodedTile fetch(LogInfo log, long tileIndex, int width) {
    for (int attempt = 1; ; attempt++) {
      waitForEndOfPause(log);
      try {
        return source.fetch(log, tileIndex, width);
      } catch (CtFetchException e) {
        // An interrupted fetch looks like an unavailable log.
        if ((e.reason() != Reason.UNAVAILABLE && e.reason() != Reason.BAD_BODY)
            || Thread.currentThread().isInterrupted()) {
          throw e;
        }
        Duration wait = waitAfter(e, attempt);
        long until = timer.nanos() + wait.toNanos();
        pauseUntil.accumulateAndGet(until, (a, b) -> a - b > 0 ? a : b);
        if (attempt >= attempts) {
          throw e;
        }
        LOG.info(
            "tile {} of {}: attempt {} failed, next in {} ms: {}",
            tileIndex,
            log.name(),
            attempt,
            wait.toMillis(),
            e.getMessage());
      }
    }
  }

  private void waitForEndOfPause(LogInfo log) {
    try {
      for (long left = pauseUntil.get() - timer.nanos();
          left > 0;
          left = pauseUntil.get() - timer.nanos()) {
        timer.sleep(Duration.ofNanos(left));
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CtFetchException(Reason.UNAVAILABLE, "interrupted, waiting for " + log.name(), e);
    }
  }

  private static Duration waitAfter(CtFetchException e, int attempt) {
    if (e instanceof LogUnavailableException u && u.retryAfter().isPresent()) {
      Duration asked = u.retryAfter().get();
      return asked.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : asked.plusSeconds(1);
    }
    long millis = Math.min(MAX_WAIT.toMillis(), 1_000L << Math.min(attempt - 1, 10));
    return Duration.ofMillis(millis + ThreadLocalRandom.current().nextLong(millis / 2 + 1));
  }
}
