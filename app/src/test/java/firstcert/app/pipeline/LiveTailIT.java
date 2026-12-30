package firstcert.app.pipeline;

import static firstcert.app.pipeline.PipelineFixtures.FROM;
import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static firstcert.app.pipeline.PipelineFixtures.TILE_FILES;
import static firstcert.app.pipeline.PipelineFixtures.TO;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.pipeline.LiveTail.Summary;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.ct.Checkpoint;
import firstcert.ct.CtFetchException;
import firstcert.ct.LogUnavailableException;
import firstcert.ct.TileNotFoundException;
import firstcert.ct.TileSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Saved tiles and a scripted tree size on a simulated clock; a real PostgreSQL. */
class LiveTailIT {
  private static final long UNAVAILABLE = -1;

  /** Jumps to the time that is waited for. */
  private static final class FakeTicker implements LiveTail.Ticker {
    long now = 1_000;

    @Override
    public long nanoTime() {
      return now;
    }

    @Override
    public void sleepUntil(long nanoTime) {
      now = Math.max(now, nanoTime);
    }
  }

  private final FakeTicker ticker = new FakeTicker();
  private final List<Long> pollSeconds = new ArrayList<>();

  /** Follows the log; the last tree size is the one read after the last poll. */
  private Summary tail(TileSource source, long... treeSizes) {
    LiveTail tail =
        new LiveTail(
            new Pipeline(PipelineFixtures.INDEX, PipelineFixtures.SCORER, 8, 4),
            TestDb.STORE,
            TestDb.LEASES,
            source,
            log -> {
              long size = treeSizes[pollSeconds.size()];
              pollSeconds.add(Duration.ofNanos(ticker.now).toSeconds());
              if (size == UNAVAILABLE) {
                throw new LogUnavailableException(503, Optional.empty(), "checkpoint");
              }
              return new Checkpoint("origin", size, new byte[32], List.of(), "");
            },
            LOG,
            TestDb.PROVENANCE,
            ticker);
    return tail.run(LiveTail.POLL.multipliedBy(treeSizes.length - 2));
  }

  private static List<String> units(long job) {
    return TestDb.query(
        """
        SELECT start_idx / 256, end_idx / 256, done_upto / 256, state FROM work_units
        WHERE job_id = ? ORDER BY start_idx
        """,
        job);
  }

  @Test
  void eachGroupOfNewFullTilesIsOneUnit() {
    Summary s =
        tail(
            TILE_FILES,
            FROM * 256 + 10, // tile FROM is still partial
            FROM * 256 + 255,
            (FROM + 2) * 256 + 5,
            (FROM + 1) * 256, // an old checkpoint from a cache
            (FROM + 2) * 256 + 9,
            TO * 256,
            TO * 256 + 3);
    assertEquals(List.of(0L, 5L, 10L, 15L, 20L, 25L, 25L), pollSeconds);
    assertEquals(
        new Summary(
            s.jobId(), 2, 256 * (TO - FROM), FROM * 256 + 10, TO * 256 + 3, TO * 256, 0, 3 * 256),
        s);
    long middle = FROM + 2;
    assertEquals(
        List.of(
            FROM + " " + middle + " " + middle + " done", middle + " " + TO + " " + TO + " done"),
        units(s.jobId()));
    assertTrue(TestDb.alerts(s.jobId()) > 0);
    assertEquals(
        List.of("live t"),
        TestDb.query("SELECT kind, finished_at IS NOT NULL FROM jobs WHERE job_id = ?", s.jobId()));
  }

  @Test
  void aLogWithoutNewTilesGivesNoUnit() {
    Summary s = tail(TILE_FILES, TO * 256, TO * 256 + 100, TO * 256 + 200);
    assertEquals(0, s.units());
    assertEquals(0, s.maxLag());
    assertEquals(List.of(), units(s.jobId()));
  }

  @Test
  void aShortOutageIsSurvived() {
    AtomicInteger fetches = new AtomicInteger();
    TileSource flaky =
        (log, tile, width) -> {
          // The last tile is missing at first, after the first four could be committed.
          if (tile == TO - 1 && fetches.incrementAndGet() == 1) {
            throw new TileNotFoundException("not in the cache yet");
          }
          return TILE_FILES.fetch(log, tile, width);
        };
    Summary s = tail(flaky, UNAVAILABLE, FROM * 256, UNAVAILABLE, TO * 256, TO * 256, UNAVAILABLE);
    assertEquals(List.of(0L, 5L, 10L, 15L, 20L, 20L), pollSeconds);
    assertEquals(0, s.lag());
    assertEquals(256 * (TO - FROM), s.maxLag());
    assertEquals(1, s.units());
    assertEquals(List.of(FROM + " " + TO + " " + TO + " done"), units(s.jobId()));
    assertEquals(2, fetches.get());
  }

  /** The log grows during the last unit: the tail has saved all it knew of, and is behind. */
  @Test
  void theFinalLagIsMeasuredAgainstANewCheckpoint() {
    Summary s = tail(TILE_FILES, FROM * 256, (FROM + 1) * 256, (FROM + 4) * 256 + 255);
    assertEquals((FROM + 1) * 256, s.savedUpto());
    assertEquals(3 * 256, s.lag());
    assertEquals(3 * 256, s.maxLag());
  }

  @Test
  void anUnfinishedUnitAtTheEndIsNotASuccess() {
    TileSource down =
        (log, tile, width) -> {
          throw new LogUnavailableException(503, Optional.empty(), "tile");
        };
    PipelineException e =
        assertThrows(
            PipelineException.class, () -> tail(down, FROM * 256, TO * 256, TO * 256, TO * 256));
    assertEquals(Reason.FETCH_FAILED, e.reason());
    assertTrue(String.valueOf(e.getMessage()).endsWith("lag 1280"), e.getMessage());
    e =
        assertThrows(
            PipelineException.class, () -> new LiveTailIT().tail(down, UNAVAILABLE, UNAVAILABLE));
    assertInstanceOf(LogUnavailableException.class, e.getCause());
  }

  @Test
  void aBrokenTileEndsTheTailAtOnce() {
    TileSource broken =
        (log, tile, width) -> {
          throw new CtFetchException(CtFetchException.Reason.TOO_LARGE, "tile");
        };
    PipelineException e =
        assertThrows(
            PipelineException.class, () -> tail(broken, FROM * 256, TO * 256, TO * 256, TO * 256));
    assertInstanceOf(CtFetchException.class, e.getCause());
    assertEquals(2, pollSeconds.size());
  }
}
