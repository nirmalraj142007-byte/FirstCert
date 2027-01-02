package firstcert.app.db;

import firstcert.app.results.RunInfo;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.VerifiedCheckpoint;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Reads and writes logs, their checkpoints, watchlists and jobs. Thread-safe. */
public final class JobStore {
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
   * @param detectors as {@code Detectors.of} reads them
   */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  public record Provenance(
      Watchlist watchlist,
      byte @Nullable [] indexSha,
      byte[] scorerSha,
      RunInfo run,
      String detectors) {
    /** FirstCert alone. */
    public Provenance(
        Watchlist watchlist, byte @Nullable [] indexSha, byte[] scorerSha, RunInfo run) {
      this(watchlist, indexSha, scorerSha, run, "firstcert");
    }
  }

  /**
   * The entries {@code startIdx} (inclusive) to {@code endIdx} (exclusive) of a log: at least one
   * tile, and full tiles only.
   */
  public record LogRange(short logId, long startIdx, long endIdx) {
    public LogRange {
      if (startIdx < 0
          || endIdx <= startIdx
          || startIdx % TileClient.FULL_WIDTH != 0
          || endIdx % TileClient.FULL_WIDTH != 0) {
        throw new IllegalArgumentException(
            "not a range of full tiles: " + startIdx + " to " + endIdx + " of log " + logId);
      }
    }
  }

  /** A replay job found by what it covers. */
  public record ReplayJob(long jobId, boolean finished) {}

  /**
   * A job as it is stored.
   *
   * @param scorerSha null in jobs from before alerts were scored
   * @param detectors as {@code Detectors.of} reads them
   * @param logs names of the logs that its units read, by their database id
   */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  public record Job(
      Kind kind,
      byte[] watchlistSha,
      byte @Nullable [] scorerSha,
      String detectors,
      Map<Short, String> logs) {}

  private final Db db;

  public JobStore(Db db) {
    this.db = db;
  }

  /** The database id of a log; the log is added on first use. */
  public short logId(LogInfo log) {
    return db.retrying(c -> {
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

  /**
   * Keeps a checkpoint that the log has signed. Of several with the same size the newest one stays.
   *
   * @throws DbException if the log has signed another root for the same size: it shows different
   *     trees to different readers
   */
  public void saveCheckpoint(short logId, VerifiedCheckpoint checkpoint) {
    db.retrying(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              INSERT INTO checkpoints AS c (log_id, tree_size, root_hash, signed_note, signed_at)
              VALUES (?, ?, ?, ?, ?)
              ON CONFLICT (log_id, tree_size) DO UPDATE
              SET signed_note = CASE WHEN excluded.signed_at > c.signed_at
                    THEN excluded.signed_note ELSE c.signed_note END,
                  signed_at = greatest(c.signed_at, excluded.signed_at), fetched_at = now()
              WHERE c.root_hash = excluded.root_hash
              """)) {
        s.setShort(1, logId);
        s.setLong(2, checkpoint.treeSize());
        s.setBytes(3, checkpoint.rootHash());
        s.setString(4, checkpoint.rawNote());
        s.setObject(5, checkpoint.signedAt().atOffset(ZoneOffset.UTC));
        if (s.executeUpdate() == 0) {
          throw new DbException(
              DbException.Reason.CONFLICTING_ROW, "another root is stored for " + checkpoint);
        }
      }
      return true;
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
    return db.transaction(c -> insertJob(c, kind, p));
  }

  /** {@link #createJob} as a part of the caller's transaction. */
  public static long insertJob(Connection c, Kind kind, Provenance p) throws SQLException {
    byte[] watchlistSha = p.watchlist().sha256();
    saveWatchlist(c, p.watchlist(), watchlistSha);
    try (PreparedStatement s =
        c.prepareStatement(
            """
            INSERT INTO jobs (kind, watchlist_sha, index_sha, scorer_sha, git_sha, env,
                              detectors)
            VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING job_id
            """)) {
      s.setString(1, kind.name().toLowerCase(Locale.ROOT));
      s.setBytes(2, watchlistSha);
      s.setBytes(3, p.indexSha());
      s.setBytes(4, p.scorerSha());
      s.setString(5, p.run().gitSha());
      s.setString(6, p.run().env());
      s.setString(7, p.detectors());
      try (ResultSet r = s.executeQuery()) {
        r.next();
        return r.getLong(1);
      }
    }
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
   * The replay job whose units together cover exactly these ranges, with this watchlist, scorer
   * configuration and detectors: a finished one if there is any, else the newest. The index file
   * and the version of FirstCert are not compared.
   */
  public Optional<ReplayJob> findReplay(Provenance p, List<LogRange> ranges) {
    byte[] watchlistSha = p.watchlist().sha256();
    return db.retrying(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              WITH wanted AS (
                SELECT * FROM unnest(?::smallint[], ?::bigint[], ?::bigint[])
                  AS w (log_id, start_idx, end_idx)
              ), covered AS (
                SELECT j.job_id, j.finished_at, u.log_id, min(u.start_idx) AS start_idx,
                       max(u.end_idx) AS end_idx, sum(u.end_idx - u.start_idx) AS entries
                FROM jobs j JOIN work_units u ON u.job_id = j.job_id
                WHERE j.kind = 'replay' AND j.watchlist_sha = ? AND j.scorer_sha = ?
                  AND j.detectors = ?
                GROUP BY j.job_id, u.log_id
              )
              SELECT c.job_id, c.finished_at IS NOT NULL
              FROM covered c LEFT JOIN wanted w
                ON w.log_id = c.log_id AND w.start_idx = c.start_idx AND w.end_idx = c.end_idx
                  AND c.entries = c.end_idx - c.start_idx
              GROUP BY c.job_id, c.finished_at
              HAVING count(*) = count(w.log_id) AND count(*) = (SELECT count(*) FROM wanted)
              ORDER BY 2 DESC, 1 DESC LIMIT 1
              """)) {
        s.setArray(1, c.createArrayOf("int2", ranges.stream().map(LogRange::logId).toArray()));
        s.setArray(2, c.createArrayOf("int8", ranges.stream().map(LogRange::startIdx).toArray()));
        s.setArray(3, c.createArrayOf("int8", ranges.stream().map(LogRange::endIdx).toArray()));
        s.setBytes(4, watchlistSha);
        s.setBytes(5, p.scorerSha());
        s.setString(6, p.detectors());
        try (ResultSet r = s.executeQuery()) {
          return r.next()
              ? Optional.of(new ReplayJob(r.getLong(1), r.getBoolean(2)))
              : Optional.empty();
        }
      }
    });
  }

  /** Empty if there is no such job. */
  public Optional<Job> job(long jobId) {
    return db.retrying(c -> {
      Map<Short, String> logs = new HashMap<>();
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT log_id, name FROM logs
              WHERE log_id IN (SELECT log_id FROM work_units WHERE job_id = ?)
              """)) {
        s.setLong(1, jobId);
        try (ResultSet r = s.executeQuery()) {
          while (r.next()) {
            logs.put(r.getShort(1), r.getString(2));
          }
        }
      }
      try (PreparedStatement s =
          c.prepareStatement(
              "SELECT kind, watchlist_sha, scorer_sha, detectors FROM jobs WHERE job_id = ?")) {
        s.setLong(1, jobId);
        try (ResultSet r = s.executeQuery()) {
          return r.next()
              ? Optional.of(
                  new Job(
                      Kind.valueOf(r.getString(1).toUpperCase(Locale.ROOT)),
                      r.getBytes(2),
                      r.getBytes(3),
                      r.getString(4),
                      logs))
              : Optional.empty();
        }
      }
    });
  }

  /**
   * Marks the job as finished if every unit of it is done. The first time that is recorded stays.
   *
   * @return whether the job is finished
   */
  public boolean finishJob(long jobId) {
    return db.retrying(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              UPDATE jobs SET finished_at = coalesce(finished_at, now())
              WHERE job_id = ? AND NOT EXISTS (
                SELECT 1 FROM work_units WHERE job_id = ? AND state <> 'done')
              """)) {
        s.setLong(1, jobId);
        s.setLong(2, jobId);
        return s.executeUpdate() == 1;
      }
    });
  }
}
