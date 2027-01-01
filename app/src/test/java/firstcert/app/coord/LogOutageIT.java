package firstcert.app.coord;

import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.db.Db;
import firstcert.app.db.JobResults;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.pipeline.LogAccess;
import firstcert.app.pipeline.PipelineException;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.RunStats;
import firstcert.app.pipeline.TestDb;
import firstcert.ct.CtFetchException;
import firstcert.ct.LogUnavailableException;
import firstcert.ct.TileSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The log stops answering in the middle of a job, in seconds instead of minutes (R11). */
class LogOutageIT {
  private static final short LOG_ID = 1;
  private static final long TILES = 6L * JobPlanner.UNIT_ENTRIES / 256;
  private static final Duration LEASE = Duration.ofSeconds(1);

  private final Db beats = TestDb.openForHeartbeats();

  /** Gives a unit up after one second without a commit, as the real one does after two minutes. */
  private final Heartbeater heartbeater =
      new Heartbeater(
          new LeaseRepository(beats, LEASE), Duration.ofMillis(200), Duration.ofSeconds(1));

  private final AtomicBoolean down = new AtomicBoolean();

  private final TileSource log =
      (l, tile, width) -> {
        if (down.get()) {
          throw new LogUnavailableException(503, Optional.empty(), "down");
        }
        pause();
        return PipelineFixtures.DISTINCT.fetch(l, tile, width);
      };

  private static void pause() {
    try {
      Thread.sleep(20);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new LogUnavailableException(0, Optional.empty(), "interrupted", e);
    }
  }

  @AfterEach
  void close() {
    heartbeater.close();
    beats.close();
  }

  private static long job() {
    return JobPlanner.createReplayJob(
        TestDb.DB, TestDb.PROVENANCE, List.of(new LogRange(LOG_ID, 0, TILES * 256)));
  }

  private Worker worker() {
    return new Worker(
        PipelineFixtures.pipeline(8, 4),
        TestDb.STORE,
        new LeaseRepository(TestDb.DB, LEASE),
        heartbeater,
        "a",
        4);
  }

  private static CompletableFuture<RunStats> start(Worker w, long job, TileSource src) {
    return CompletableFuture.supplyAsync(() -> w.run(job, src, Map.of(LOG_ID, LOG)));
  }

  private void takeDown(long job) throws InterruptedException {
    while (TestDb.number("SELECT sum(done_upto - start_idx) FROM work_units WHERE job_id = ?", job)
        < 20 * 256) {
      Thread.sleep(5);
    }
    down.set(true);
  }

  private void finishAndCompare(long job) {
    down.set(false);
    worker().run(job, log, Map.of(LOG_ID, LOG));
    long reference = job();
    worker().run(reference, PipelineFixtures.DISTINCT, Map.of(LOG_ID, LOG));
    JobResults results = new JobResults(TestDb.DB);
    assertEquals(results.digest(reference), results.digest(job));
    assertTrue(results.audit(job).ok());
  }

  /** Units are given back and claimed again, but the worker stays and the job is finished. */
  @Test
  void theWorkerWaitsForTheLog() throws Exception {
    LogAccess access = PipelineFixtures.access(Duration.ofMillis(300), Duration.ofSeconds(30));
    long job = job();
    CompletableFuture<RunStats> run = start(worker(), job, access.tiles(log));
    takeDown(job);
    Thread.sleep(4_000);
    assertTrue(!run.isDone(), "the worker has ended");
    down.set(false);
    run.get(60, TimeUnit.SECONDS);
    assertTrue(TestDb.STORE.finishJob(job));
    assertTrue(
        TestDb.number("SELECT max(lease_epoch) FROM work_units WHERE job_id = ?", job) > 1,
        "no unit was given back");
    finishAndCompare(job);
  }

  @Test
  void afterTooLongItEndsWithAClearErrorAndReleasesItsUnits() throws Exception {
    LogAccess access = PipelineFixtures.access(Duration.ofMillis(300), Duration.ofSeconds(3));
    long job = job();
    CompletableFuture<RunStats> run = start(worker(), job, access.tiles(log));
    takeDown(job);
    ExecutionException e =
        assertThrows(ExecutionException.class, () -> run.get(30, TimeUnit.SECONDS));
    PipelineException failure = assertInstanceOf(PipelineException.class, e.getCause());
    assertEquals(
        CtFetchException.Reason.OUTAGE,
        assertInstanceOf(CtFetchException.class, failure.getCause()).reason());
    finishAndCompare(job);
  }

  @Test
  void aWorkerThatIsToldToStopDoesNotWaitForTheLog() throws Exception {
    LogAccess access = PipelineFixtures.access(Duration.ofMinutes(1), Duration.ofMinutes(10));
    long job = job();
    Worker worker = worker();
    CompletableFuture<RunStats> run = start(worker, job, access.tiles(log));
    takeDown(job);
    Thread.sleep(300);
    worker.stop();
    access.stopWaiting();
    run.get(5, TimeUnit.SECONDS); // without an error
    finishAndCompare(job);
  }
}
