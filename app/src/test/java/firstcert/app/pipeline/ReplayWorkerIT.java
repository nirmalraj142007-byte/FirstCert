package firstcert.app.pipeline;

import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.coord.Heartbeater;
import firstcert.app.coord.JobPlanner;
import firstcert.app.coord.Lease;
import firstcert.app.coord.LeaseRepository;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.LogUnavailableException;
import firstcert.ct.TileSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Whole replays with real tiles, real heartbeats and a real PostgreSQL. */
class ReplayWorkerIT {
  private static final short FIRST = 1;
  private static final short SECOND = 2;
  private static final Map<Short, LogInfo> LOGS = Map.of(FIRST, LOG, SECOND, LOG);
  private static final Duration LEASE = Duration.ofSeconds(10);

  private final Pipeline pipeline =
      new Pipeline(PipelineFixtures.INDEX, PipelineFixtures.SCORER, 8, 4);
  private final Db connection = TestDb.openForHeartbeats();

  /** Beats often, so that a lost lease is noticed soon. */
  private final Heartbeater quick =
      new Heartbeater(new LeaseRepository(connection, LEASE), Duration.ofMillis(100));

  /** Never beats during a test. */
  private final Heartbeater silent =
      new Heartbeater(new LeaseRepository(connection, Duration.ofHours(10)), Duration.ofHours(1));

  @AfterEach
  void close() {
    quick.close();
    silent.close();
    connection.close();
  }

  private ReplayWorker worker(String name, Heartbeater h) {
    return new ReplayWorker(pipeline, TestDb.STORE, TestDb.LEASES, h, name);
  }

  private static long job(LogRange... ranges) {
    return JobPlanner.createReplayJob(TestDb.DB, TestDb.PROVENANCE, List.of(ranges));
  }

  private static LogRange tiles(short log, long from, long to) {
    return new LogRange(log, from * 256, to * 256);
  }

  private static List<String> units(long job) {
    return TestDb.query(
        "SELECT state, end_idx - done_upto, lease_epoch, owner FROM work_units WHERE job_id = ?"
            + " ORDER BY unit_id",
        job);
  }

  /** What is stored, whoever stored it. */
  private static List<String> alerts(long job) {
    return TestDb.query(
        "SELECT log_id, entry_idx, name, registrable, brand_id, score FROM alerts WHERE job_id = ?"
            + " ORDER BY log_id, entry_idx, name, brand_id",
        job);
  }

  private static void expire(long job) {
    TestDb.execute(
        "UPDATE work_units SET lease_expires_at = now() - interval '1 s' WHERE state = 'leased'"
            + " AND job_id = "
            + job);
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "condition not reached");
      Thread.sleep(10);
    }
  }

  @Test
  void oneJobCoversBothLogsAndIsFinishedAfterItsLastUnit() {
    long job = job(tiles(FIRST, 10, 80), tiles(SECOND, 0, 6));
    RunStats stats = worker("a", quick).run(job, PipelineFixtures.ENDLESS, LOGS);
    assertEquals(76 * 256, stats.entries() + stats.rejected());
    assertEquals(List.of("done 0 1 a", "done 0 1 a", "done 0 1 a"), units(job));
    assertEquals(
        List.of("t"),
        TestDb.query("SELECT finished_at IS NOT NULL FROM jobs WHERE job_id = ?", job));

    // Running it again changes nothing.
    List<String> before = alerts(job);
    assertTrue(!before.isEmpty());
    assertEquals(0, worker("b", quick).run(job, PipelineFixtures.ENDLESS, LOGS).entries());
    assertEquals(before, alerts(job));
    assertEquals(List.of("done 0 1 a", "done 0 1 a", "done 0 1 a"), units(job));
  }

  /** What replay --reuse does after a failure. */
  @Test
  void aFailedUnitIsReleasedAndTheJobGoesOnFromItsProgress() {
    long job = job(tiles(FIRST, 0, 74));
    TileSource broken =
        (log, tile, width) -> {
          if (tile == 70) {
            awaitProgress(job, 68 * 256);
            throw new LogUnavailableException(503, Optional.empty(), "tile");
          }
          return PipelineFixtures.ENDLESS.fetch(log, tile, width);
        };
    PipelineException e =
        assertThrows(PipelineException.class, () -> worker("a", quick).run(job, broken, LOGS));
    assertEquals(Reason.FETCH_FAILED, e.reason());
    assertEquals(List.of("done 0 1 a", "leased 1536 1 a"), units(job));
    assertEquals(false, TestDb.STORE.finishJob(job));

    long start = System.nanoTime();
    RunStats rest = worker("b", quick).run(job, PipelineFixtures.ENDLESS, LOGS);
    assertTrue(System.nanoTime() - start < Duration.ofSeconds(8).toNanos(), "waited for a lease");
    assertEquals(6 * 256, rest.entries());
    assertEquals(List.of("done 0 1 a", "done 0 2 b"), units(job));

    long whole = job(tiles(FIRST, 0, 74));
    worker("c", quick).run(whole, PipelineFixtures.ENDLESS, LOGS);
    assertEquals(alerts(whole), alerts(job));
  }

  private static void awaitProgress(long job, long doneUpto) {
    try {
      awaitTrue(() ->
          TestDb.number("SELECT max(done_upto) FROM work_units WHERE job_id = ?", job) == doneUpto);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * An old worker stops in the middle of a unit, another one takes the unit over and finishes it,
   * and then the old one wakes up. No heartbeat tells it, so only the epoch check is left.
   */
  @Test
  void anOldWorkerThatWakesUpChangesNothing() throws Exception {
    long job = job(tiles(FIRST, 0, 20));
    CountDownLatch wake = new CountDownLatch(1);
    CompletableFuture<Void> triedAgain = new CompletableFuture<>();
    // Every eight tiles another saved one, so that the rest of the unit has alerts of its own.
    TileSource tiles =
        (log, tile, width) ->
            PipelineFixtures.TILE_FILES.fetch(log, PipelineFixtures.FROM + tile / 8, width);
    TileSource sleepy =
        (log, tile, width) -> {
          if (tile == 9) {
            awaitQuietly(wake);
            triedAgain.complete(null);
          }
          return tiles.fetch(log, tile, width);
        };
    CompletableFuture<RunStats> old =
        CompletableFuture.supplyAsync(() -> worker("old", silent).run(job, sleepy, LOGS));
    awaitProgress(job, 8 * 256);

    expire(job);
    RunStats taken = worker("new", quick).run(job, tiles, LOGS);
    assertEquals(12 * 256, taken.entries());
    List<String> before = alerts(job);
    List<String> unitsBefore = units(job);
    assertEquals(List.of("done 0 2 new"), unitsBefore);

    wake.countDown();
    // The old one is fenced, finds nothing to claim and ends without an error.
    assertEquals(0, old.get(30, TimeUnit.SECONDS).entries());
    assertTrue(triedAgain.isDone());
    assertEquals(before, alerts(job));
    assertEquals(unitsBefore, units(job));
    assertEquals(
        List.of("1 old", "2 new"),
        TestDb.query(
            "SELECT DISTINCT epoch, committed_by FROM alerts WHERE job_id = ? ORDER BY 1", job));
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** The tile never comes, so without the stop the run would hang. */
  @Test
  void aLostLeaseStopsTheRunningPipeline() throws Exception {
    long job = job(tiles(FIRST, 0, 8));
    CountDownLatch never = new CountDownLatch(1);
    TileSource stuck =
        (log, tile, width) -> {
          if (tile == 6) {
            awaitQuietly(never);
          }
          return PipelineFixtures.ENDLESS.fetch(log, tile, width);
        };
    CompletableFuture<RunStats> old =
        CompletableFuture.supplyAsync(() -> worker("old", quick).run(job, stuck, LOGS));
    awaitProgress(job, 4 * 256);
    // Expiry and claim in one step, because a heartbeat every 100 ms would revive the lease.
    TestDb.execute(
        "UPDATE work_units SET owner = 'new', lease_epoch = lease_epoch + 1 WHERE job_id = " + job);
    Lease taken =
        new Lease(
            TestDb.number("SELECT unit_id FROM work_units WHERE job_id = ?", job),
            job,
            FIRST,
            0,
            8 * 256,
            4 * 256,
            2,
            "new");
    Thread.sleep(1_000); // the old worker has stopped by now and waits for the unit
    TestDb.LEASES.commit(taken, 4 * 256, 8 * 256, List.of(), List.of());
    assertEquals(0, old.get(10, TimeUnit.SECONDS).entries());
    assertEquals(List.of("done 0 2 new"), units(job));
  }

  /** Two workers share a job; the result is the same as from one. */
  @Test
  void twoWorkersShareAJob() throws Exception {
    long shared = job(tiles(FIRST, 0, 200));
    CompletableFuture<RunStats> a =
        CompletableFuture.supplyAsync(
            () -> worker("a", quick).run(shared, PipelineFixtures.ENDLESS, LOGS));
    CompletableFuture<RunStats> b =
        CompletableFuture.supplyAsync(
            () -> worker("b", quick).run(shared, PipelineFixtures.ENDLESS, LOGS));
    long entries = a.get(60, TimeUnit.SECONDS).entries() + b.get(60, TimeUnit.SECONDS).entries();
    assertEquals(200 * 256, entries);
    assertEquals(
        4,
        TestDb.number(
            "SELECT count(*) FROM work_units WHERE job_id = ? AND lease_epoch = 1", shared));

    long single = job(tiles(FIRST, 0, 200));
    worker("c", quick).run(single, PipelineFixtures.ENDLESS, LOGS);
    assertEquals(alerts(single), alerts(shared));
  }
}
