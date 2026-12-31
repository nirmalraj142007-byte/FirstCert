package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LeafDecoder.DecodedTile;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RetryingTileSourceTest {
  private static final DecodedTile TILE = new DecodedTile(List.of(), List.of(), 0);

  private final List<Duration> waits = new ArrayList<>();

  /** Time passes only by waiting. */
  private final RetryingTileSource.Timer timer =
      new RetryingTileSource.Timer() {
        private long nanos;

        @Override
        public long nanos() {
          return nanos;
        }

        @Override
        public void sleep(Duration d) {
          waits.add(d);
          nanos += d.toNanos();
        }
      };

  /** Fails with the given errors one after the other, then gives {@link #TILE}. */
  private RetryingTileSource failing(int attempts, RuntimeException... errors) {
    Iterator<RuntimeException> next = Arrays.asList(errors).iterator();
    TileSource source =
        (log, tile, width) -> {
          if (next.hasNext()) {
            throw next.next();
          }
          return TILE;
        };
    return new RetryingTileSource(source, attempts, timer);
  }

  private static LogUnavailableException busy(Optional<Duration> retryAfter) {
    return new LogUnavailableException(429, retryAfter, "busy");
  }

  @Test
  void waitsLongerEachTimeUpToAMinuteAndAHalf() {
    RuntimeException[] errors = new RuntimeException[9];
    Arrays.setAll(errors, i -> busy(Optional.empty()));
    assertEquals(TILE, failing(10, errors).fetch(TileSearchTest.LOG, 1, 256));
    assertEquals(9, waits.size());
    for (int i = 0; i < 9; i++) {
      long least = Math.min(60_000, 1_000L << i);
      long wait = waits.get(i).toMillis();
      assertTrue(wait >= least && wait <= least * 3 / 2, "wait " + i + " was " + wait);
    }
  }

  @Test
  void waitsAsLongAsTheLogAsks() {
    failing(3, busy(Optional.of(Duration.ofSeconds(20))), busy(Optional.of(Duration.ofDays(1))))
        .fetch(TileSearchTest.LOG, 1, 256);
    assertEquals(List.of(Duration.ofSeconds(21), Duration.ofMinutes(10)), waits);
  }

  @Test
  void givesUpAfterTheLastAttempt() {
    RetryingTileSource source =
        failing(2, busy(Optional.empty()), new CtFetchException(Reason.BAD_BODY, "cut off"));
    CtFetchException e =
        assertThrows(CtFetchException.class, () -> source.fetch(TileSearchTest.LOG, 1, 256));
    assertEquals(Reason.BAD_BODY, e.reason());
    assertEquals(1, waits.size());
  }

  /** Another request for another tile has to wait as well. */
  @Test
  void aBusyLogGetsAPauseFromEveryone() {
    RetryingTileSource source = failing(1, busy(Optional.of(Duration.ofSeconds(9))));
    assertThrows(LogUnavailableException.class, () -> source.fetch(TileSearchTest.LOG, 1, 256));
    assertEquals(List.of(), waits);
    source.fetch(TileSearchTest.LOG, 2, 256);
    assertEquals(List.of(Duration.ofSeconds(10)), waits);
  }

  @Test
  void otherErrorsAreNotRetried() {
    RetryingTileSource source = failing(5, new TileNotFoundException("gone"));
    assertThrows(TileNotFoundException.class, () -> source.fetch(TileSearchTest.LOG, 1, 256));
    assertEquals(List.of(), waits);
  }
}
