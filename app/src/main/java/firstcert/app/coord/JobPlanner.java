package firstcert.app.coord;

import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Kind;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.db.JobStore.Provenance;
import firstcert.ct.TileClient;
import java.sql.PreparedStatement;
import java.util.List;

/** Cuts a job into the work units that workers claim. */
public final class JobPlanner {
  /** 64 tiles. */
  public static final int UNIT_ENTRIES = 64 * TileClient.FULL_WIDTH;

  private JobPlanner() {}

  /**
   * Creates a replay job and its units, all in one transaction. The last unit of a range may be
   * shorter than the others.
   *
   * @param ranges at least one, and at most one for each log
   * @return the job id
   */
  public static long createReplayJob(Db db, Provenance p, List<LogRange> ranges) {
    if (ranges.isEmpty()
        || ranges.stream().map(LogRange::logId).distinct().count() != ranges.size()) {
      throw new IllegalArgumentException("a replay needs one range for each log, got " + ranges);
    }
    return db.transaction(c -> {
      long job = JobStore.insertJob(c, Kind.REPLAY, p);
      try (PreparedStatement s =
          c.prepareStatement(
              """
              INSERT INTO work_units (job_id, log_id, start_idx, end_idx, done_upto, state)
              SELECT ?, ?, first, least(first + ?, ?), first, 'pending'
              FROM generate_series(?::bigint, ?::bigint - 1, ?::bigint) AS first
              ORDER BY first
              """)) {
        for (LogRange r : ranges) {
          s.setLong(1, job);
          s.setShort(2, r.logId());
          s.setLong(3, UNIT_ENTRIES);
          s.setLong(4, r.endIdx());
          s.setLong(5, r.startIdx());
          s.setLong(6, r.endIdx());
          s.setLong(7, UNIT_ENTRIES);
          s.executeUpdate();
        }
      }
      return job;
    });
  }
}
