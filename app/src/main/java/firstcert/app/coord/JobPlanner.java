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

  /** {@link #createJob} for a replay. */
  public static long createReplayJob(Db db, Provenance p, List<LogRange> ranges) {
    return createJob(db, Kind.REPLAY, p, ranges);
  }

  /**
   * Creates a job over ranges of logs and its units, all in one transaction. The last unit of a
   * range may be shorter than the others.
   *
   * <p>Workers claim units in the order of their ids, in which the logs take turns until the
   * shorter ranges end. Otherwise all workers would first queue for the fetches of one log.
   *
   * @param ranges at least one, and at most one for each log
   * @return the job id
   */
  public static long createJob(Db db, Kind kind, Provenance p, List<LogRange> ranges) {
    if (ranges.isEmpty()
        || ranges.stream().map(LogRange::logId).distinct().count() != ranges.size()) {
      throw new IllegalArgumentException("a job needs one range for each log, got " + ranges);
    }
    return db.transaction(c -> {
      long job = JobStore.insertJob(c, kind, p);
      try (PreparedStatement s =
          c.prepareStatement(
              """
              INSERT INTO work_units (job_id, log_id, start_idx, end_idx, done_upto, state)
              SELECT ?, r.log_id, u.first, least(u.first + ?, r.end_idx), u.first, 'pending'
              FROM unnest(?::smallint[], ?::bigint[], ?::bigint[])
                  WITH ORDINALITY AS r (log_id, start_idx, end_idx, nr),
                generate_series(r.start_idx, r.end_idx - 1, ?::bigint)
                  WITH ORDINALITY AS u (first, nr)
              ORDER BY u.nr, r.nr
              """)) {
        s.setLong(1, job);
        s.setLong(2, UNIT_ENTRIES);
        s.setArray(3, c.createArrayOf("int2", ranges.stream().map(LogRange::logId).toArray()));
        s.setArray(4, c.createArrayOf("int8", ranges.stream().map(LogRange::startIdx).toArray()));
        s.setArray(5, c.createArrayOf("int8", ranges.stream().map(LogRange::endIdx).toArray()));
        s.setLong(6, UNIT_ENTRIES);
        s.executeUpdate();
      }
      return job;
    });
  }
}
