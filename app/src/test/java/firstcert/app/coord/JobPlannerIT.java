package firstcert.app.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.app.db.DbException;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.pipeline.TestDb;
import firstcert.app.results.RunInfo;
import java.util.List;
import org.junit.jupiter.api.Test;

class JobPlannerIT {
  @Test
  void aRangeIsCutIntoUnitsOf64TilesAndTheLastOneIsShorter() {
    // Neither range starts at a multiple of 64 tiles.
    long job =
        JobPlanner.createReplayJob(
            TestDb.DB,
            TestDb.PROVENANCE,
            List.of(
                new LogRange((short) 1, 256, 256 + 2 * 16_384 + 512),
                new LogRange((short) 2, 2560, 2560 + 16_384)));
    assertEquals(
        List.of(
            "1 256 16640 256 0 pending null null",
            "1 16640 33024 16640 0 pending null null",
            "1 33024 33536 33024 0 pending null null",
            "2 2560 18944 2560 0 pending null null"),
        TestDb.query(
            """
            SELECT log_id, start_idx, end_idx, done_upto, lease_epoch, state, owner,
                   lease_expires_at
            FROM work_units WHERE job_id = ? ORDER BY unit_id
            """,
            job));
    assertEquals(
        List.of("replay test-sha t f"),
        TestDb.query(
            """
            SELECT kind, git_sha, scorer_sha IS NOT NULL, finished_at IS NOT NULL
            FROM jobs WHERE job_id = ?
            """,
            job));
  }

  @Test
  void onlyRangesOfFullTilesOnePerLog() {
    long[][] bad = {{0, 0}, {512, 256}, {-256, 256}, {1, 256}, {0, 255}};
    for (long[] r : bad) {
      assertThrows(IllegalArgumentException.class, () -> new LogRange((short) 1, r[0], r[1]));
    }
    LogRange range = new LogRange((short) 1, 0, 256);
    LogRange sameLog = new LogRange((short) 1, 512, 768);
    for (List<LogRange> ranges : List.of(List.<LogRange>of(), List.of(range, sameLog))) {
      assertThrows(
          IllegalArgumentException.class,
          () -> JobPlanner.createReplayJob(TestDb.DB, TestDb.PROVENANCE, ranges));
    }
  }

  /** The job row alone would look like a job that is finished. */
  @Test
  void aFailureLeavesNoJobBehind() {
    Provenance p = TestDb.PROVENANCE;
    Provenance marked =
        new Provenance(p.watchlist(), null, p.scorerSha(), new RunInfo("run", "local", "refused"));
    TestDb.execute("ALTER TABLE work_units ADD CONSTRAINT refused CHECK (log_id <> 999)");
    try {
      assertThrows(
          DbException.class,
          () ->
              JobPlanner.createReplayJob(
                  TestDb.DB,
                  marked,
                  List.of(new LogRange((short) 1, 0, 256), new LogRange((short) 999, 0, 256))));
    } finally {
      TestDb.execute("ALTER TABLE work_units DROP CONSTRAINT refused");
    }
    assertEquals(0, TestDb.number("SELECT count(*) FROM jobs WHERE git_sha = 'refused'"));
  }
}
