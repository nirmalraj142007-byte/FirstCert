package firstcert.app.pipeline;

import static firstcert.app.pipeline.PipelineFixtures.FROM;
import static firstcert.app.pipeline.PipelineFixtures.TILE_FILES;
import static firstcert.app.pipeline.PipelineFixtures.TO;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.db.DbException;
import firstcert.app.pipeline.LiveTail.Summary;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.ct.Checkpoint;
import firstcert.ct.CheckpointInvalidException;
import firstcert.ct.CheckpointVerifier;
import firstcert.ct.CtFetchException;
import firstcert.ct.LogUnavailableException;
import firstcert.ct.MalformedCheckpointException;
import firstcert.ct.TileNotFoundException;
import firstcert.ct.TileSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Saved tiles and a scripted tree size on a simulated clock; a real PostgreSQL. */
class LiveTailIT {
  private static final long UNAVAILABLE = -1;

  private final FakeTicker ticker = new FakeTicker();
  private final List<Long> pollSeconds = new ArrayList<>();

  /** Follows the log; the last tree size is the one read after the last poll. */
  private Summary tail(TileSource source, long... treeSizes) {
    LiveTail tail =
        new LiveTail(
            PipelineFixtures.pipeline(8, 4),
            TestDb.STORE,
            TestDb.LEASES,
            source,
            log -> {
              long size = treeSizes[pollSeconds.size()];
              pollSeconds.add(Duration.ofNanos(ticker.now).toSeconds());
              if (size == UNAVAILABLE) {
                throw new LogUnavailableException(503, Optional.empty(), "checkpoint");
              }
              return TestLog.checkpoint(size, new byte[32]);
            },
            TestLog.INFO,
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

  @Test
  void everyCheckpointIsStoredWithItsSignedTime() {
    long size = TO * 256 + 77;
    tail(TILE_FILES, size, size, size);
    assertEquals(
        List.of("1 t 32 t"),
        TestDb.query(
            """
            SELECT count(*), min(signed_at) = timestamptz 'epoch' + ? * interval '1 ms',
              min(length(root_hash)), bool_and(signed_note LIKE 'test.example/%')
            FROM checkpoints WHERE tree_size = ?
            """,
            1_798_761_600_000L + size, size));
    // The same size with another root: the log does not show everybody the same tree.
    byte[] other = new byte[32];
    other[0] = 1;
    short log = TestDb.STORE.logId(TestLog.INFO);
    assertThrows(
        DbException.class, () -> TestDb.STORE.saveCheckpoint(log, TestLog.checkpoint(size, other)));
  }

  /** The layer below has waited for ten minutes already. */
  @Test
  void anOutageThatTookTooLongEndsTheTailAtOnce() {
    CtFetchException outage = new CtFetchException(CtFetchException.Reason.OUTAGE, "log");
    TileSource down =
        (log, tile, width) -> {
          throw outage;
        };
    PipelineException e =
        assertThrows(
            PipelineException.class, () -> tail(down, FROM * 256, TO * 256, TO * 256, TO * 256));
    assertSame(outage, e.getCause());
    assertEquals(2, pollSeconds.size());
    LiveTail tail =
        new LiveTail(
            PipelineFixtures.pipeline(8, 4),
            TestDb.STORE,
            TestDb.LEASES,
            TILE_FILES,
            log -> {
              throw outage;
            },
            TestLog.INFO,
            TestDb.PROVENANCE,
            ticker);
    assertSame(outage, assertThrows(CtFetchException.class, () -> tail.run(Duration.ofMinutes(1))));
  }

  /** Unlike an outage, it is not waited for, neither at the first poll nor later. */
  @Test
  void aBadSignatureEndsTheTail() {
    String good = TestLog.note(FROM * 256, new byte[32]);
    String forged = good.replace("\n" + FROM * 256 + "\n", "\n" + TO * 256 + "\n");
    String broken = good.substring(0, good.length() - 2) + "!\n";
    for (int goodPolls = 0; goodPolls < 2; goodPolls++) {
      assertThrows(CheckpointInvalidException.class, tailOf(goodPolls, good, forged));
      assertThrows(MalformedCheckpointException.class, tailOf(goodPolls, good, broken));
    }
  }

  private Executable tailOf(int goodPolls, String good, String bad) {
    AtomicInteger polls = new AtomicInteger();
    LiveTail tail =
        new LiveTail(
            PipelineFixtures.pipeline(8, 4),
            TestDb.STORE,
            TestDb.LEASES,
            TILE_FILES,
            log ->
                CheckpointVerifier.verify(
                    Checkpoint.parse(polls.getAndIncrement() < goodPolls ? good : bad), log),
            TestLog.INFO,
            TestDb.PROVENANCE,
            ticker);
    return () -> tail.run(Duration.ofMinutes(1));
  }
}
