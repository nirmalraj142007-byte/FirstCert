package firstcert.app.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.db.FencedCommitException;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.TestDb;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Eight workers that lose some of their leases, and go on as if they had not noticed. */
@Tag("stress")
class LeaseStressTest {
  private static final int WORKERS = 8;
  private static final int STEPS = 4;
  private static final long UNIT = JobPlanner.UNIT_ENTRIES;

  /** 1,000 units in two logs, the last one of each log shorter. */
  private static final List<LogRange> RANGES =
      List.of(
          new LogRange((short) 1, 512, 512 + 599 * UNIT + 1024),
          new LogRange((short) 2, 0, 399 * UNIT + 2048));

  private final LongAdder expired = new LongAdder();
  private final LongAdder fenced = new LongAdder();
  private final LongAdder commits = new LongAdder();

  @Test
  void everyRangeIsCommittedExactlyOnce() throws Exception {
    // Only in the test database: every change of done_upto, written by the same transaction.
    TestDb.execute(
        """
        CREATE TABLE progress_log (
          seq bigserial PRIMARY KEY, job_id bigint, unit_id bigint, epoch bigint,
          old_upto bigint, new_upto bigint)
        """);
    TestDb.execute(
        """
        CREATE FUNCTION log_progress() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          INSERT INTO progress_log (job_id, unit_id, epoch, old_upto, new_upto)
          VALUES (new.job_id, new.unit_id, new.lease_epoch, old.done_upto, new.done_upto);
          RETURN NULL;
        END $$
        """);
    TestDb.execute(
        """
        CREATE TRIGGER log_progress AFTER UPDATE ON work_units FOR EACH ROW
        WHEN (old.done_upto IS DISTINCT FROM new.done_upto) EXECUTE FUNCTION log_progress()
        """);
    try {
      long job = JobPlanner.createReplayJob(TestDb.DB, TestDb.PROVENANCE, RANGES);
      assertEquals(1_000, TestDb.number("SELECT count(*) FROM work_units WHERE job_id = ?", job));
      try (ExecutorService threads = Executors.newFixedThreadPool(WORKERS)) {
        List<Future<?>> workers = new ArrayList<>();
        for (int i = 0; i < WORKERS; i++) {
          String name = "w" + i;
          SplittableRandom random = new SplittableRandom(42 + i);
          workers.add(threads.submit(() -> work(job, name, random)));
        }
        for (Future<?> w : workers) {
          w.get();
        }
      }
      System.out.println(
          "leases: " + commits + " commits, " + expired + " expired, " + fenced + " fenced");
      check(job);
    } finally {
      TestDb.execute("DROP TRIGGER log_progress ON work_units");
      TestDb.execute("DROP FUNCTION log_progress");
      TestDb.execute("DROP TABLE progress_log");
    }
  }

  private void work(long job, String name, SplittableRandom random) {
    while (!TestDb.STORE.finishJob(job)) {
      Optional<Lease> unit = TestDb.LEASES.claim(job, name);
      if (unit.isEmpty()) {
        sleep(5); // the others are finishing theirs
        continue;
      }
      try {
        process(unit.get(), random);
      } catch (FencedCommitException e) {
        fenced.increment();
      }
    }
  }

  private void process(Lease l, SplittableRandom random) {
    int expiresAt = random.nextDouble() < 0.02 ? random.nextInt(STEPS) : -1;
    long step = Math.max(256, (l.endIdx() - l.startIdx()) / STEPS);
    long done = l.doneUpto();
    for (int i = 0; done < l.endIdx(); i++) {
      sleep(random.nextInt(6));
      if (i == expiresAt) {
        LeaseRepositoryIT.expire(l);
        expired.increment();
        // Wake up at any time, or right after another worker's claim. Until that worker's first
        // commit the progress is still the same, and only the epoch stops this one.
        if (random.nextBoolean()) {
          sleep(random.nextInt(20));
        } else {
          awaitClaim(l);
        }
      }
      long next = Math.min(done + step, l.endIdx());
      TestDb.LEASES.commit(
          l, done, next, next - done, List.of(alert(l, done)), List.of(), List.of());
      commits.increment();
      done = next;
    }
  }

  /** Not for ever: near the end of the job nobody may be left to claim it. */
  private static void awaitClaim(Lease l) {
    for (int i = 0; i < 50; i++) {
      if (TestDb.number("SELECT lease_epoch FROM work_units WHERE unit_id = ?", l.unitId())
          != l.epoch()) {
        return;
      }
      sleep(1);
    }
  }

  /** One for each step, recognizable by the entry index. */
  private static AlertCandidate alert(Lease l, long index) {
    byte[] leaf = ByteBuffer.allocate(10).putShort(l.logId()).putLong(index).array();
    return new AlertCandidate("log", index, leaf, 0, "a.com", "a.com", "a.com", null, 5);
  }

  private void check(long job) {
    assertTrue(expired.sum() > 0 && fenced.sum() > 0, "no worker lost a unit");
    assertEquals(
        List.of("done 1000"),
        TestDb.query(
            "SELECT state, count(*) FROM work_units WHERE job_id = ? AND done_upto = end_idx"
                + " GROUP BY state",
            job));
    long entries = RANGES.stream().mapToLong(r -> r.endIdx() - r.startIdx()).sum();
    assertEquals(
        List.of(entries + " " + commits),
        TestDb.query(
            "SELECT sum(new_upto - old_upto), count(*) FROM progress_log WHERE job_id = ?", job));
    assertEquals(
        0,
        TestDb.number(
            "SELECT count(*) FROM progress_log WHERE job_id = ? AND new_upto <= old_upto", job),
        "done_upto went back");
    // Each change starts where the one before ended, from the first entry of the unit to the last,
    // and no epoch commits after a newer one.
    assertEquals(
        0,
        TestDb.number(
            """
            SELECT count(*) FROM (
              SELECT p.*, u.start_idx, u.end_idx,
                     lag(new_upto) OVER w AS before, lag(epoch) OVER w AS epoch_before,
                     lead(seq) OVER w AS after
              FROM progress_log p JOIN work_units u USING (unit_id)
              WHERE p.job_id = ? WINDOW w AS (PARTITION BY unit_id ORDER BY seq)) x
            WHERE old_upto <> coalesce(before, start_idx) OR epoch < epoch_before
              OR (after IS NULL AND new_upto <> end_idx)
            """,
            job));
    // Also counted once each, although several workers did some of the units.
    assertEquals(
        List.of("1000 " + entries + " 0"),
        TestDb.query(
            """
            SELECT count(*), sum(processed), sum(rejected)
            FROM unit_audits a JOIN work_units u USING (unit_id)
            WHERE u.job_id = ? AND a.processed + a.rejected = a.range_size
              AND a.range_size = u.end_idx - u.start_idx
            """,
            job));
    // Every alert was stored under the epoch that held the unit then. A pair that does not match
    // would be two rows, more than there are commits.
    assertEquals(
        List.of(commits + " " + commits + " " + commits),
        TestDb.query(
            """
            SELECT count(*), count(p.seq), count(a.alert_id)
            FROM (SELECT p.*, u.log_id FROM progress_log p JOIN work_units u USING (unit_id)
                  WHERE p.job_id = ?) p
            FULL JOIN (SELECT * FROM alerts WHERE job_id = ?) a
              ON a.log_id = p.log_id AND a.entry_idx = p.old_upto AND a.epoch = p.epoch
            """,
            job,
            job));
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
