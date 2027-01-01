package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.ct.CtFetchException;
import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.ForbiddenException;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogFiles;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.LogUnavailableException;
import firstcert.ct.TileClient;
import firstcert.ct.TileNotFoundException;
import firstcert.ct.TileSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/** One thread on a simulated clock, except where threads matter. */
class LogAccessTest {
  private static final LogInfo LOG = TestLog.INFO;
  private static final DecodedTile TILE = new DecodedTile(List.of(), List.of(), 0);

  private final FakeTicker ticker = new FakeTicker();
  private final long start = ticker.now;
  private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
  private long treeSize = 1_000;
  private int checkpoints;
  private int requests;

  private final LogFiles files =
      (log, path) -> {
        checkpoints++;
        return TestLog.note(treeSize, new byte[32]).getBytes(StandardCharsets.UTF_8);
      };

  private final LogAccess access =
      new LogAccess(files, ticker, new Random(1), metrics, LogAccess.Times.NORMAL);

  private Duration passed() {
    return Duration.ofNanos(ticker.now - start);
  }

  private static LogUnavailableException unavailable(Optional<Duration> retryAfter) {
    return new LogUnavailableException(503, retryAfter, "test");
  }

  /**
   * A log whose answer depends on the time since the start; every request takes a second.
   *
   * @param failure null for a good answer
   */
  private TileSource log(LongFunction<? extends Optional<? extends RuntimeException>> failure) {
    return access.tiles((log, tile, width) -> {
      requests++;
      ticker.pass(Duration.ofSeconds(1));
      Optional<? extends RuntimeException> e = failure.apply(passed().toSeconds());
      if (e.isPresent()) {
        throw e.get();
      }
      return TILE;
    });
  }

  private TileSource downFor(Duration d) {
    return log(
        s -> s < d.toSeconds() ? Optional.of(unavailable(Optional.empty())) : Optional.empty());
  }

  /** Many more than 8 requests fail, but while the breaker is open only one a minute is sent. */
  @Test
  void anOutageOfNearlyTenMinutesIsWaitedFor() {
    assertSame(TILE, downFor(Duration.ofSeconds(595)).fetch(LOG, 0, 256));
    assertTrue(passed().compareTo(Duration.ofMinutes(12)) < 0, passed().toString());
    assertTrue(requests > RetryPolicy.MAX_ATTEMPTS && requests < 25, "requests " + requests);
    assertTrue(metrics.get("breaker_open_total").counter().count() >= 8);
    assertEquals(requests - 1, metrics.get("retries").counter().count(), 2);
  }

  @Test
  void aLongerOutageEndsWithAClearError() {
    CtFetchException e =
        assertThrows(CtFetchException.class, () -> downFor(Duration.ofDays(1)).fetch(LOG, 0, 256));
    assertEquals(Reason.OUTAGE, e.reason());
    assertInstanceOf(LogUnavailableException.class, e.getCause());
    assertTrue(passed().compareTo(Duration.ofMinutes(10)) >= 0, passed().toString());
    assertTrue(passed().compareTo(Duration.ofMinutes(12)) < 0, passed().toString());
    assertTrue(String.valueOf(e.getMessage()).contains("has answered none of"), e.getMessage());
  }

  /** The pause is nobody's failure, and the minutes of an outage long ago do not count. */
  @Test
  void onlyAnOutageThatSomebodySawCounts() {
    TileSource flaky = downFor(Duration.ofSeconds(3));
    access.stopWaiting(); // so that the one request fails at once
    assertThrows(LogUnavailableException.class, () -> flaky.fetch(LOG, 0, 256));
    LogAccess other = new LogAccess(files, ticker, new Random(1), metrics, LogAccess.Times.NORMAL);
    int[] left = {1};
    TileSource source =
        other.tiles((log, tile, width) -> {
          if (left[0]-- > 0) {
            throw unavailable(Optional.empty());
          }
          return TILE;
        });
    source.fetch(LOG, 0, 256);
    ticker.pass(Duration.ofHours(1));
    left[0] = 1;
    assertSame(TILE, source.fetch(LOG, 1, 256));
  }

  /** The others get their tiles, so the log is there and something is wrong with this one. */
  @Test
  void oneBadTileFailsAfterEightAttempts() {
    TileSource[] source = new TileSource[1];
    source[0] =
        access.tiles((log, tile, width) -> {
          if (tile == 1) {
            return TILE;
          }
          requests++;
          source[0].fetch(log, 1, width);
          throw unavailable(Optional.empty());
        });
    assertThrows(LogUnavailableException.class, () -> source[0].fetch(LOG, 0, 256));
    assertEquals(RetryPolicy.MAX_ATTEMPTS, requests);
  }

  /** The log answers, but always with rubbish: that is no outage. */
  @Test
  void aBodyThatStaysWrongFailsAfterEightAttempts() {
    TileSource source = log(s -> Optional.of(new CtFetchException(Reason.BAD_BODY, "not a tile")));
    CtFetchException e = assertThrows(CtFetchException.class, () -> source.fetch(LOG, 0, 256));
    assertEquals(Reason.BAD_BODY, e.reason());
    assertEquals(RetryPolicy.MAX_ATTEMPTS, requests);
  }

  @Test
  void retryAfterIsAPauseForEveryRequest() throws InterruptedException {
    TileSource source =
        log(s ->
            s <= 1
                ? Optional.of(unavailable(Optional.of(Duration.ofSeconds(90))))
                : Optional.empty());
    source.fetch(LOG, 0, 256);
    assertEquals(2, requests);
    assertEquals(92, passed().toSeconds());
  }

  @Test
  void whatIsNotThereIsNotAskedForAgain() {
    TileSource source = log(s -> Optional.of(new TileNotFoundException("x")));
    for (int i = 0; i < 20; i++) { // and it does not open the breaker
      assertThrows(TileNotFoundException.class, () -> source.fetch(LOG, 0, 256));
    }
    assertEquals(20, requests);
    assertEquals(List.of(), ticker.sleeps);
  }

  private TileSource forbidden(int times) {
    return log(s ->
        requests <= times
            ? Optional.of(new ForbiddenException(Optional.empty(), "x"))
            : Optional.empty());
  }

  @Test
  void forbiddenInsideTheTreeIsARefusal() {
    treeSize = 1_024;
    assertSame(TILE, forbidden(3).fetch(LOG, 3, 256));
    assertEquals(4, requests);
    assertEquals(1, checkpoints); // once it is known to be inside, that stays so
    requests = 0;
    assertThrowsStatus403(() -> forbidden(Integer.MAX_VALUE).fetch(LOG, 3, 256));
  }

  /** Nobody gets an answer, so this is an outage in the end. */
  private static void assertThrowsStatus403(Runnable r) {
    CtFetchException e = assertThrows(CtFetchException.class, r::run);
    assertEquals(Reason.OUTAGE, e.reason());
    assertEquals(403, assertInstanceOf(LogUnavailableException.class, e.getCause()).status());
  }

  @Test
  void forbiddenPastTheTreeIsNotFound() {
    treeSize = 1_023;
    assertThrows(TileNotFoundException.class, () -> forbidden(1).fetch(LOG, 3, 256));
    assertEquals(1, requests);
    // The log has grown since: only a new checkpoint tells.
    treeSize = 1_024;
    requests = 0;
    assertSame(TILE, forbidden(1).fetch(LOG, 3, 256));
    assertEquals(2, checkpoints);
  }

  /** The log may have deleted a partial tile once the full one is there. */
  @Test
  void forbiddenForAnOldPartialTileIsNotFound() {
    treeSize = 1_024;
    assertThrows(TileNotFoundException.class, () -> forbidden(1).fetch(LOG, 3, 100));
    treeSize = 1_100;
    requests = 0;
    assertSame(TILE, forbidden(1).fetch(LOG, 4, 70));
  }

  @Test
  void forbiddenForTheCheckpointIsARefusal() {
    int[] left = {2};
    LogFiles refusing =
        (log, path) -> {
          if (left[0]-- > 0) {
            throw new ForbiddenException(Optional.empty(), path);
          }
          return files.read(log, path);
        };
    LogAccess a = new LogAccess(refusing, ticker, new Random(1), metrics, LogAccess.Times.NORMAL);
    assertEquals(1_000, a.files().checkpoint(LOG).treeSize());
    assertEquals(-1, left[0], "two refusals and one answer");
  }

  @Test
  void hashTilesGoThroughItToo() {
    int[] left = {1};
    LogFiles flaky =
        (log, path) -> {
          if (left[0]-- > 0) {
            throw unavailable(Optional.empty());
          }
          return new byte[] {7};
        };
    LogAccess a = new LogAccess(flaky, ticker, new Random(1), metrics, LogAccess.Times.NORMAL);
    assertEquals(7, a.files().read(LOG, TileClient.hashTilePath(1, 0, 3))[0]);
  }

  @Test
  void whoeverWaitsEndsWhenToldToStop() throws InterruptedException {
    LogAccess real =
        new LogAccess(files, Ticker.SYSTEM, new Random(1), metrics, LogAccess.Times.NORMAL);
    TileSource down =
        real.tiles((log, tile, width) -> {
          throw unavailable(Optional.of(Duration.ofMinutes(5)));
        });
    Thread waiting =
        Thread.ofPlatform()
            .daemon()
            .start(
                () -> assertThrows(LogUnavailableException.class, () -> down.fetch(LOG, 0, 256)));
    Thread.sleep(300);
    assertTrue(waiting.isAlive());
    real.stopWaiting();
    assertTrue(waiting.join(Duration.ofSeconds(2)), "still waiting");
  }

  /** An interrupted request says nothing about the log and is not sent again. */
  @Test
  void anInterruptEndsIt() {
    TileSource interrupted =
        access.tiles((log, tile, width) -> {
          requests++;
          Thread.currentThread().interrupt();
          throw unavailable(Optional.empty());
        });
    for (int i = 0; i < 2 * CircuitBreaker.FAILURES; i++) {
      assertThrows(LogUnavailableException.class, () -> interrupted.fetch(LOG, 0, 256));
      assertTrue(Thread.interrupted());
    }
    assertEquals(2 * CircuitBreaker.FAILURES, requests);
    assertEquals(0, metrics.get("breaker_open_total").counter().count());
  }
}
