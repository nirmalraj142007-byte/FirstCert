package firstcert.app.coord;

import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.db.Db;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.TestDb;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("stress")
class ThreadLeakTest {
  private static final int UNITS = 100;
  private static final int TILES = 4;

  @Test
  void aHundredUnitsLeaveNoThreadsBehind() throws InterruptedException {
    ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    try (Db connection = TestDb.openForHeartbeats();
        Heartbeater heartbeater =
            new Heartbeater(
                new LeaseRepository(connection, Duration.ofSeconds(10)), Duration.ofSeconds(1))) {
      Worker worker =
          new Worker(
              PipelineFixtures.pipeline(8, 4), TestDb.STORE, TestDb.LEASES, heartbeater, "a", 4);
      run(worker); // fills the connection pool and starts the threads that carry virtual ones
      Thread.sleep(2_000); // matching threads end after a second without work
      int baseline = threads.getThreadCount();
      long started = threads.getTotalStartedThreadCount();

      run(worker);

      // The carriers of virtual threads come and go; everything else must be gone soon.
      long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
      while (Math.abs(threads.getThreadCount() - baseline) > 2 && System.nanoTime() < deadline) {
        Thread.sleep(100);
      }
      int after = threads.getThreadCount();
      System.out.println(
          "threads: "
              + baseline
              + " before, "
              + after
              + " after, "
              + (threads.getTotalStartedThreadCount() - started)
              + " started");
      assertTrue(Math.abs(after - baseline) <= 2, after + " threads instead of " + baseline);
    }
  }

  private static void run(Worker worker) {
    long job = TestDb.newJob();
    TestDb.execute(
        "INSERT INTO work_units (job_id, log_id, start_idx, end_idx, done_upto, state) SELECT "
            + (job + ", 1, first, first + " + TILES * 256 + ", first, 'pending'")
            + (" FROM generate_series(0, " + (UNITS * TILES * 256 - 1) + ", " + TILES * 256 + ")")
            + " AS first");
    assertEquals(
        UNITS * TILES * 256L,
        worker.run(job, PipelineFixtures.DISTINCT, Map.of((short) 1, LOG)).entries());
    assertEquals(
        UNITS,
        TestDb.number("SELECT count(*) FROM work_units WHERE job_id = ? AND state = 'done'", job));
  }
}
