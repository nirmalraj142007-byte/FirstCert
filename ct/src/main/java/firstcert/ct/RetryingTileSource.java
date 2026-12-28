package firstcert.ct;

import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asks another source again when a log is busy, unreachable or breaks off in the middle of a tile.
 * It waits as long as the log's Retry-After says, otherwise 1, 2, 4, ... up to 60 seconds, each
 * with up to 50% added at random. Other errors are passed on at once.
 */
public final class RetryingTileSource implements TileSource {
  private static final Logger LOG = LoggerFactory.getLogger(RetryingTileSource.class);
  private static final Duration MAX_WAIT = Duration.ofSeconds(60);
  private static final Duration MAX_RETRY_AFTER = Duration.ofMinutes(10);

  private final TileSource source;
  private final int attempts;
  private final Sleeper sleeper;

  /** Waits; replaced in tests. */
  interface Sleeper {
    void sleep(Duration d) throws InterruptedException;
  }

  /**
   * Wraps a source.
   *
   * @param attempts how often a tile is asked for before its error is passed on
   */
  public RetryingTileSource(TileSource source, int attempts) {
    this(source, attempts, Thread::sleep);
  }

  RetryingTileSource(TileSource source, int attempts, Sleeper sleeper) {
    this.source = source;
    this.attempts = attempts;
    this.sleeper = sleeper;
  }

  @Override
  public DecodedTile fetch(LogInfo log, long tileIndex, int width) {
    for (int attempt = 1; ; attempt++) {
      try {
        return source.fetch(log, tileIndex, width);
      } catch (CtFetchException e) {
        boolean retry = e.reason() == Reason.UNAVAILABLE || e.reason() == Reason.BAD_BODY;
        // An interrupted fetch looks like an unavailable log.
        if (!retry || attempt >= attempts || Thread.currentThread().isInterrupted()) {
          throw e;
        }
        Duration wait = waitAfter(e, attempt);
        LOG.info(
            "tile {} of {}: attempt {} failed, next in {} ms: {}",
            tileIndex,
            log.name(),
            attempt,
            wait.toMillis(),
            e.getMessage());
        try {
          sleeper.sleep(wait);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw e;
        }
      }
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
