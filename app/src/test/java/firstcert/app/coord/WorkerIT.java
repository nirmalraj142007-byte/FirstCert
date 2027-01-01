package firstcert.app.coord;

import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.db.Db;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.pipeline.Pipeline;
import firstcert.app.pipeline.PipelineException;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.RunStats;
import firstcert.app.pipeline.TestDb;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Whole replays with real tiles, real heartbeats and a real PostgreSQL. */
class WorkerIT {
  private static final short FIRST = 1;
  private static final short SECOND = 2;
  private static final Map<Short, LogInfo> LOGS = Map.of(FIRST, LOG, SECOND, LOG);
  private static final Duration LEASE = Duration.ofSeconds(10);
  private static final int UNITS = 4;

  private final Pipeline pipeline = PipelineFixtures.pipeline(8, 4);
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

  private Worker worker(String name, Heartbeater h, int units) {
    return new Worker(pipeline, TestDb.STORE, TestDb.LEASES, h, name, units);
  }

  private Worker worker(String name) {
    return worker(name, quick, UNITS);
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

  /** The keys of the stored alerts, whoever stored them. */
  private static List<String> alerts(long job) {
    return TestDb.query(
        "SELECT detector, encode(leaf_hash, 'hex'), brand_id, registrable FROM alerts"
            + " WHERE job_id = ? ORDER BY 1, 2, 3, 4",
        job);
  }

  /** Every entry of every unit was counted once, by whichever worker. */
  private static void assertCountedOnce(long job, long entries) {
    assertEquals(
        List.of(entries + " " + entries + " 0"),
        TestDb.query(
            """
            SELECT sum(u.end_idx - u.start_idx), sum(a.processed + a.rejected),
                   count(*) FILTER (WHERE a.processed + a.rejected IS DISTINCT FROM a.range_size
                     OR a.range_size <> u.end_idx - u.start_idx)
            FROM work_units u LEFT JOIN unit_audits a USING (unit_id) WHERE u.job_id = ?
            """,
            job));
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
    RunStats stats = worker("a").run(job, PipelineFixtures.DISTINCT, LOGS);
    assertEquals(76 * 256, stats.entries() + stats.rejected());
    assertCountedOnce(job, 76 * 256);
    assertEquals(List.of("done 0 1 a", "done 0 1 a", "done 0 1 a"), units(job));
    assertEquals(
        List.of("t"),
        TestDb.query("SELECT finished_at IS NOT NULL FROM jobs WHERE job_id = ?", job));

    // Running it again changes nothing.
    List<String> before = alerts(job);
    assertTrue(!before.isEmpty());
    assertEquals(0, worker("b").run(job, PipelineFixtures.DISTINCT, LOGS).entries());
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
          return PipelineFixtures.DISTINCT.fetch(log, tile, width);
        };
    PipelineException e =
        assertThrows(PipelineException.class, () -> worker("a", quick, 1).run(job, broken, LOGS));
    assertEquals(Reason.FETCH_FAILED, e.reason());
    assertEquals(List.of("done 0 1 a", "leased 1536 1 a"), units(job));
    assertEquals(false, TestDb.STORE.finishJob(job));

    long start = System.nanoTime();
    RunStats rest = worker("b").run(job, PipelineFixtures.DISTINCT, LOGS);
    assertTrue(System.nanoTime() - start < Duration.ofSeconds(8).toNanos(), "waited for a lease");
    assertEquals(6 * 256, rest.entries());
    assertEquals(List.of("done 0 1 a", "done 0 2 b"), units(job));

    long whole = job(tiles(FIRST, 0, 74));
    worker("c").run(whole, PipelineFixtures.DISTINCT, LOGS);
    assertEquals(alerts(whole), alerts(job));
    assertCountedOnce(job, 74 * 256);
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
    TileSource sleepy =
        (log, tile, width) -> {
          if (tile == 9) {
            awaitQuietly(wake);
            triedAgain.complete(null);
          }
          return PipelineFixtures.DISTINCT.fetch(log, tile, width);
        };
    Worker old = worker("old", silent, 1);
    CompletableFuture<RunStats> oldRun =
        CompletableFuture.supplyAsync(() -> old.run(job, sleepy, LOGS));
    awaitProgress(job, 8 * 256);

    expire(job);
    RunStats taken = worker("new").run(job, PipelineFixtures.DISTINCT, LOGS);
    assertEquals(12 * 256, taken.entries());
    List<String> before = alerts(job);
    List<String> unitsBefore = units(job);
    assertEquals(List.of("done 0 2 new"), unitsBefore);

    wake.countDown();
    // The old one is fenced, finds nothing to claim and ends without an error.
    assertEquals(0, oldRun.get(30, TimeUnit.SECONDS).entries());
    assertEquals(1, old.fencedCommits());
    assertTrue(triedAgain.isDone());
    assertCountedOnce(job, 20 * 256);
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
          return PipelineFixtures.DISTINCT.fetch(log, tile, width);
        };
    CompletableFuture<RunStats> old =
        CompletableFuture.supplyAsync(() -> worker("old", quick, 1).run(job, stuck, LOGS));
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
    TestDb.LEASES.commit(taken, 4 * 256, 8 * 256, 4 * 256, List.of(), List.of(), List.of());
    assertEquals(0, old.get(10, TimeUnit.SECONDS).entries());
    assertEquals(List.of("done 0 2 new"), units(job));
  }

  /** Two workers with four units each share a job; the result is the same as from one. */
  @Test
  void twoWorkersShareAJob() throws Exception {
    long shared = job(tiles(FIRST, 0, 300), tiles(SECOND, 1_000, 1_300));
    CompletableFuture<RunStats> a =
        CompletableFuture.supplyAsync(
            () -> worker("a").run(shared, PipelineFixtures.DISTINCT, LOGS));
    CompletableFuture<RunStats> b =
        CompletableFuture.supplyAsync(
            () -> worker("b").run(shared, PipelineFixtures.DISTINCT, LOGS));
    long entries = a.get(60, TimeUnit.SECONDS).entries() + b.get(60, TimeUnit.SECONDS).entries();
    assertEquals(600 * 256, entries);
    assertCountedOnce(shared, 600 * 256);
    assertEquals(
        List.of("10 2"),
        TestDb.query(
            "SELECT count(*), count(DISTINCT owner) FROM work_units WHERE job_id = ?"
                + " AND lease_epoch = 1",
            shared));

    long single = job(tiles(FIRST, 0, 300), tiles(SECOND, 1_000, 1_300));
    worker("c", quick, 1).run(single, PipelineFixtures.DISTINCT, LOGS);
    assertTrue(alerts(single).size() > 600);
    assertEquals(alerts(single), alerts(shared));
  }

  /** Slow enough to be stopped in the middle, and the first tiles of each unit are committed. */
  private static final TileSource SLOW =
      (log, tile, width) -> {
        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(e);
        }
        return PipelineFixtures.DISTINCT.fetch(log, tile, width);
      };

  private static long free(long job) {
    return TestDb.number(
        "SELECT count(*) FROM work_units WHERE job_id = ? AND done_upto > start_idx"
            + " AND state = 'leased' AND lease_expires_at <= now()",
        job);
  }

  private static void awaitFourUnitsInWork(long job) throws InterruptedException {
    awaitTrue(() ->
        TestDb.number(
                "SELECT count(*) FROM work_units WHERE job_id = ? AND done_upto > start_idx", job)
            == UNITS);
  }

  @Test
  void anInterruptedWorkerReleasesItsLeasesWithinFiveSeconds() throws Exception {
    long job = job(tiles(FIRST, 0, 64 * 6));
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread run =
        Thread.ofPlatform()
            .daemon()
            .start(() -> {
              try {
                worker("a").run(job, SLOW, LOGS);
              } catch (PipelineException e) {
                thrown.set(e);
              }
            });
    awaitFourUnitsInWork(job);
    run.interrupt();
    assertTrue(run.join(Duration.ofSeconds(5)), "still running");
    assertEquals(
        Reason.INTERRUPTED, assertInstanceOf(PipelineException.class, thrown.get()).reason());
    assertEquals(4, free(job));
    finishAndCompare(job);
  }

  /** What SIGTERM does. The tiles in work are not thrown away, and no lease has to run out. */
  @Test
  void aStoppedWorkerFinishesItsTilesAndReleasesItsLeases() throws Exception {
    long job = job(tiles(FIRST, 0, 64 * 6));
    AtomicInteger fetched = new AtomicInteger();
    TileSource counting =
        (log, tile, width) -> {
          fetched.incrementAndGet();
          return SLOW.fetch(log, tile, width);
        };
    Worker worker = worker("a");
    CompletableFuture<RunStats> run =
        CompletableFuture.supplyAsync(() -> worker.run(job, counting, LOGS));
    awaitFourUnitsInWork(job);
    worker.stop();
    RunStats stats = run.get(10, TimeUnit.SECONDS);
    assertEquals(4, free(job));
    assertEquals(fetched.get() * 256L, stats.entries() + stats.rejected());
    assertEquals(
        fetched.get() * 256L,
        TestDb.number("SELECT sum(done_upto - start_idx) FROM work_units WHERE job_id = ?", job));
    finishAndCompare(job);
  }

  private void finishAndCompare(long job) {
    assertEquals(false, TestDb.STORE.finishJob(job));
    long start = System.nanoTime();
    worker("b").run(job, PipelineFixtures.DISTINCT, LOGS);
    assertTrue(System.nanoTime() - start < Duration.ofSeconds(8).toNanos(), "waited for a lease");
    assertCountedOnce(job, 64 * 6 * 256);
    long whole = job(tiles(FIRST, 0, 64 * 6));
    worker("c").run(whole, PipelineFixtures.DISTINCT, LOGS);
    assertEquals(alerts(whole), alerts(job));
  }
}
