package firstcert.app.db;

import firstcert.app.db.DbException.Reason;
import firstcert.app.results.RunInfo;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import firstcert.ct.LogList.LogInfo;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Reads and writes logs, watchlists, jobs and the work units of a single node. Thread-safe. */
public final class JobStore {
  /** Owner and lease epoch of units that are processed without a coordinator. */
  static final String LOCAL_OWNER = "local";

  static final long LOCAL_EPOCH = 0;

  /** Why a job runs. */
  public enum Kind {
    LIVE,
    REPLAY,
    RETROHUNT
  }

  /**
   * What a job ran with.
   *
   * @param indexSha SHA-256 of the index file, or null if the index was built in memory
   * @param scorerSha SHA-256 of the scorer's configuration and keywords
   */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  public record Provenance(
      Watchlist watchlist, byte @Nullable [] indexSha, byte[] scorerSha, RunInfo run) {}

  /** A replay job of one range. */
  public record ReplayJob(long jobId, boolean finished) {}

  private final Db db;

  public JobStore(Db db) {
    this.db = db;
  }

  /** The database id of a log; the log is added on first use. */
  public short logId(LogInfo log) {
    return db.transaction(c -> {
      Short known = findLog(c, log);
      if (known != null) {
        return known;
      }
      try (PreparedStatement lock =
          c.prepareStatement("LOCK TABLE logs IN SHARE ROW EXCLUSIVE MODE")) {
        lock.execute();
      }
      try (PreparedStatement s =
          c.prepareStatement(
              """
              INSERT INTO logs (log_id, operator, name, monitoring_url, public_key, key_id,
                                temporal_start, temporal_end)
              SELECT coalesce(max(log_id), 0) + 1, ?, ?, ?, ?, ?, ?, ? FROM logs
              ON CONFLICT (key_id) DO NOTHING
              """)) {
        s.setString(1, log.operator());
        s.setString(2, log.name());
        s.setString(3, log.monitoringPrefix().toString());
        s.setBytes(4, log.publicKeyDer());
        s.setBytes(5, log.logId());
        s.setObject(6, bound(log.temporalStart()));
        s.setObject(7, bound(log.temporalEnd()));
        s.executeUpdate();
      }
      Short added = findLog(c, log);
      if (added == null) {
        throw new IllegalStateException("log " + log.name() + " was not stored");
      }
      return added;
    });
  }

  private static @Nullable Short findLog(Connection c, LogInfo log) throws SQLException {
    try (PreparedStatement s = c.prepareStatement("SELECT log_id FROM logs WHERE key_id = ?")) {
      s.setBytes(1, log.logId());
      try (ResultSet r = s.executeQuery()) {
        return r.next() ? r.getShort(1) : null;
      }
    }
  }

  /** NULL for the open ends that {@link LogInfo} writes as MIN and MAX. */
  private static @Nullable OffsetDateTime bound(Instant t) {
    return t.equals(Instant.MIN) || t.equals(Instant.MAX) ? null : t.atOffset(ZoneOffset.UTC);
  }

  /** Creates a job, and stores the watchlist if it is new. */
  public long createJob(Kind kind, Provenance p) {
    byte[] watchlistSha = p.watchlist().sha256();
    return db.transaction(c -> {
      saveWatchlist(c, p.watchlist(), watchlistSha);
      try (PreparedStatement s =
          c.prepareStatement(
              """
              INSERT INTO jobs (kind, watchlist_sha, index_sha, scorer_sha, git_sha, env)
              VALUES (?, ?, ?, ?, ?, ?) RETURNING job_id
              """)) {
        s.setString(1, kind.name().toLowerCase(Locale.ROOT));
        s.setBytes(2, watchlistSha);
        s.setBytes(3, p.indexSha());
        s.setBytes(4, p.scorerSha());
        s.setString(5, p.run().gitSha());
        s.setString(6, p.run().env());
        try (ResultSet r = s.executeQuery()) {
          r.next();
          return r.getLong(1);
        }
      }
    });
  }

  private static void saveWatchlist(Connection c, Watchlist w, byte[] sha) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            """
            INSERT INTO watchlists (watchlist_sha, tranco_list_id, brand_count) VALUES (?, ?, ?)
            ON CONFLICT DO NOTHING
            """)) {
      s.setBytes(1, sha);
      s.setString(2, w.trancoListId());
      s.setInt(3, w.brands().size());
      if (s.executeUpdate() == 0) {
        return; // stored before, together with its brands
      }
    }
    try (PreparedStatement s =
        c.prepareStatement(
            """
            INSERT INTO brands (watchlist_sha, brand_id, label, tranco_rank, tier)
            VALUES (?, ?, ?, ?, ?)
            """)) {
      for (Brand b : w.brands()) {
        s.setBytes(1, sha);
        s.setInt(2, b.id());
        s.setString(3, b.label());
        s.setInt(4, b.trancoRank());
        s.setInt(5, b.tier());
        s.addBatch();
      }
      s.executeBatch();
    }
  }

  /**
   * The local replay job that covers exactly this range of the log with this watchlist and scorer
   * configuration: a finished one if there is any, else the newest. The index file and the version
   * of FirstCert are not compared.
   */
  public Optional<ReplayJob> findReplay(Provenance p, short logId, long startIdx, long endIdx) {
    byte[] watchlistSha = p.watchlist().sha256();
    return db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT j.job_id, j.finished_at IS NOT NULL
              FROM jobs j JOIN work_units u ON u.job_id = j.job_id
              WHERE j.kind = 'replay' AND j.watchlist_sha = ? AND j.scorer_sha = ?
                AND u.owner = ? AND u.log_id = ? AND u.start_idx = ? AND u.end_idx = ?
              ORDER BY 2 DESC, 1 DESC LIMIT 1
              """)) {
        s.setBytes(1, watchlistSha);
        s.setBytes(2, p.scorerSha());
        s.setString(3, LOCAL_OWNER);
        s.setShort(4, logId);
        s.setLong(5, startIdx);
        s.setLong(6, endIdx);
        try (ResultSet r = s.executeQuery()) {
          return r.next()
              ? Optional.of(new ReplayJob(r.getLong(1), r.getBoolean(2)))
              : Optional.empty();
        }
      }
    });
  }

  /** Records that every unit of the job is done. */
  public void finishJob(long jobId) {
    db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement("UPDATE jobs SET finished_at = now() WHERE job_id = ?")) {
        s.setLong(1, jobId);
        return s.executeUpdate();
      }
    });
  }

  /**
   * The unit of a job for the entries {@code startIdx} (inclusive) to {@code endIdx} (exclusive),
   * held by this node. An existing unit is returned with its progress, a missing one is created.
   */
  public WorkUnit openUnit(long jobId, short logId, long startIdx, long endIdx) {
    return db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              INSERT INTO work_units
                (job_id, log_id, start_idx, end_idx, done_upto, owner, lease_epoch, state)
              VALUES (?, ?, ?, ?, ?, ?, ?, 'leased')
              ON CONFLICT (job_id, log_id, start_idx) DO NOTHING
              """)) {
        s.setLong(1, jobId);
        s.setShort(2, logId);
        s.setLong(3, startIdx);
        s.setLong(4, endIdx);
        s.setLong(5, startIdx);
        s.setString(6, LOCAL_OWNER);
        s.setLong(7, LOCAL_EPOCH);
        s.executeUpdate();
      }
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT unit_id, end_idx, done_upto FROM work_units
              WHERE job_id = ? AND log_id = ? AND start_idx = ?
              """)) {
        s.setLong(1, jobId);
        s.setShort(2, logId);
        s.setLong(3, startIdx);
        try (ResultSet r = s.executeQuery()) {
          r.next();
          if (r.getLong(2) != endIdx) {
            throw new DbException(
                Reason.CONFLICTING_ROW,
                "unit " + r.getLong(1) + " ends at " + r.getLong(2) + ", not at " + endIdx);
          }
          // Always the local epoch, never the stored one: a unit that a coordinator has leased
          // to a node must stay fenced against this process.
          return new WorkUnit(
              r.getLong(1), jobId, logId, startIdx, endIdx, r.getLong(3), LOCAL_OWNER, LOCAL_EPOCH);
        }
      }
    });
  }

  /**
   * Marks a unit as done.
   *
   * @throws FencedCommitException if it is not complete or no longer held at this epoch
   */
  public void finishUnit(WorkUnit unit) {
    db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              UPDATE work_units SET state = 'done', updated_at = now()
              WHERE unit_id = ? AND lease_epoch = ? AND done_upto = ? AND end_idx = done_upto
              """)) {
        s.setLong(1, unit.unitId());
        s.setLong(2, unit.epoch());
        s.setLong(3, unit.endIdx());
        if (s.executeUpdate() == 0) {
          throw new FencedCommitException(unit, unit.endIdx());
        }
        return true;
      }
    });
  }
}
