package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.config.Config;
import firstcert.app.coord.Heartbeater;
import firstcert.app.coord.JobPlanner;
import firstcert.app.coord.LeaseRepository;
import firstcert.app.coord.Worker;
import firstcert.app.db.Db;
import firstcert.app.db.JobResults;
import firstcert.app.db.JobResults.Digest;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.LogRange;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileSource;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** PostgreSQL stands still for ten seconds in the middle of a replay (R49). */
class BackpressureIT {
  private static final int UNIT_TILES = JobPlanner.UNIT_ENTRIES / 256;
  private static final int UNITS = 6;
  private static final int UNITS_AT_ONCE = 4;

  /** Tiles of each unit that are committed before the pause. */
  private static final int BEFORE = 8;

  private static final long MAX_GROWTH = 200L << 20;

  /** As in a real worker, so units are lost during the pause and claimed again. */
  private static final Duration LEASE = Duration.ofSeconds(10);

  @Test
  void aDatabaseThatStandsStillStopsTheFetching() throws Exception {
    try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17")) {
      postgres.start();
      Config config =
          Config.fromEnv(
              Map.of(
                  "FC_DB_URL", postgres.getJdbcUrl(),
                  "FC_DB_USER", postgres.getUsername(),
                  "FC_DB_PASSWORD", postgres.getPassword()));
      try (Db db = Db.open(config, true);
          Db beats = Db.openForHeartbeats(config);
          Heartbeater heartbeater =
              new Heartbeater(new LeaseRepository(beats, LEASE), Duration.ofSeconds(3))) {
        check(postgres, db, heartbeater);
      }
    }
  }

  private static void check(PostgreSQLContainer postgres, Db db, Heartbeater heartbeater)
      throws Exception {
    Digest reference =
        new JobResults(db).digest(replay(db, heartbeater, PipelineFixtures.DISTINCT));
    assertTrue(reference.alerts() > 0);

    // The fetches wait at the same place in each unit, so no claim can be in flight at the pause.
    CountDownLatch paused = new CountDownLatch(1);
    AtomicInteger fetched = new AtomicInteger();
    TileSource source =
        (log, tile, width) -> {
          if (tile % UNIT_TILES >= BEFORE) {
            awaitQuietly(paused);
          }
          fetched.incrementAndGet();
          return PipelineFixtures.DISTINCT.fetch(log, tile, width);
        };
    // Room for every fetch, or those that wait in one unit would keep the other units out.
    Pipeline pipeline = PipelineFixtures.pipeline(UNITS_AT_ONCE * UNIT_TILES, 4);
    long job = newJob(db);
    FutureTask<RunStats> run =
        new FutureTask<>(() -> worker(db, heartbeater, pipeline).run(job, source, logs(db)));
    Thread.ofPlatform().daemon().start(run);
    awaitTrue(() -> committedTiles(db, job) == UNITS_AT_ONCE * BEFORE);
    final long heapBefore = liveHeap();

    String container = postgres.getContainerId();
    var docker = DockerClientFactory.instance().client();
    docker.pauseContainerCmd(container).exec();
    long start = System.nanoTime();
    int stalled;
    long growth;
    try {
      paused.countDown();
      sleepUntil(start, 6);
      stalled = fetched.get();
      growth = liveHeap() - heapBefore;
      sleepUntil(start, 10);
      assertEquals(stalled, fetched.get(), "fetching must stand still while nothing is committed");
    } finally {
      docker.unpauseContainerCmd(container).exec();
    }
    // Work went on during the pause, but only to the end of the units that were claimed.
    assertTrue(stalled > UNITS_AT_ONCE * BEFORE, "fetched " + stalled);
    assertTrue(stalled <= UNITS_AT_ONCE * UNIT_TILES, "fetched " + stalled);

    // The worker outlasts the pause. It does not count what it did of units that it lost.
    assertTrue(run.get(60, TimeUnit.SECONDS).entries() <= 256L * UNITS * UNIT_TILES);
    assertTrue(pipeline.maxQueueSize() <= Pipeline.QUEUE_TILES, "" + pipeline.maxQueueSize());
    assertTrue(growth < MAX_GROWTH, "the heap grew by " + (growth >> 20) + " MiB");
    assertEquals(reference, new JobResults(db).digest(job));
    assertTrue(new JobResults(db).audit(job).ok());
    System.out.printf(
        "pause of 10 s: %d of %d tiles fetched, at most %d waited, heap %+d MiB, %d units lost%n",
        stalled,
        UNITS * UNIT_TILES,
        pipeline.maxQueueSize(),
        growth >> 20,
        number(db, "SELECT count(*) FROM work_units WHERE job_id = ? AND lease_epoch > 1", job));
  }

  private static long replay(Db db, Heartbeater heartbeater, TileSource source) {
    long job = newJob(db);
    worker(db, heartbeater, PipelineFixtures.pipeline(64, 4)).run(job, source, logs(db));
    return job;
  }

  private static Worker worker(Db db, Heartbeater heartbeater, Pipeline pipeline) {
    return new Worker(
        pipeline,
        new JobStore(db),
        new LeaseRepository(db, LEASE),
        heartbeater,
        "a",
        UNITS_AT_ONCE);
  }

  private static Map<Short, LogInfo> logs(Db db) {
    return Map.of(new JobStore(db).logId(PipelineFixtures.LOG), PipelineFixtures.LOG);
  }

  private static long newJob(Db db) {
    short log = new JobStore(db).logId(PipelineFixtures.LOG);
    return JobPlanner.createReplayJob(
        db,
        TestDb.PROVENANCE,
        List.of(new LogRange(log, 0, (long) UNITS * JobPlanner.UNIT_ENTRIES)));
  }

  private static long committedTiles(Db db, long job) {
    return number(
        db, "SELECT sum(done_upto - start_idx) / 256 FROM work_units WHERE job_id = ?", job);
  }

  private static long number(Db db, String sql, long job) {
    return db.transaction(c -> {
      try (PreparedStatement s = c.prepareStatement(sql)) {
        s.setLong(1, job);
        try (ResultSet r = s.executeQuery()) {
          r.next();
          return r.getLong(1);
        }
      }
    });
  }

  /** What is still in use after a collection. */
  private static long liveHeap() {
    System.gc();
    return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
  }

  private static void sleepUntil(long start, int seconds) throws InterruptedException {
    TimeUnit.NANOSECONDS.sleep(start + TimeUnit.SECONDS.toNanos(seconds) - System.nanoTime());
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "condition not reached");
      Thread.sleep(20);
    }
  }
}
