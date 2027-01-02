package firstcert.app.coord;

import firstcert.app.db.Db;
import firstcert.app.db.DbErrors;
import firstcert.app.db.DbException;
import firstcert.app.db.FencedCommitException;
import firstcert.app.db.MatchCodes;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.Rejected;
import firstcert.app.pipeline.RetryPolicy;
import firstcert.core.match.Match;
import firstcert.ct.MalformedEntryException;
import firstcert.ct.TileClient;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Who works on which unit, and the only place that writes the progress of units, alerts, rejected
 * entries, the counts of {@code unit_audits} and the Merkle roots of the tiles. Thread-safe.
 *
 * <p>Two rules keep workers apart. Only PostgreSQL's clock decides when a lease has run out and the
 * unit may be claimed again. And every claim raises the unit's epoch, which every commit compares:
 * a worker that lost its unit without noticing, however late it wakes up, changes nothing. An
 * expired lease alone does not stop a commit, as long as nobody has claimed the unit since.
 */
public final class LeaseRepository {
  private static final Logger LOG = LoggerFactory.getLogger(LeaseRepository.class);

  private static final RetryPolicy RETRIES = RetryPolicy.forDatabase();

  /** Owner and epoch of units that a single node processes without leases. */
  private static final String LOCAL_OWNER = "local";

  private static final long LOCAL_EPOCH = 0;

  /** For the statements that only touch one unit. A heartbeat has to fail well within a lease. */
  static final int UNIT_TIMEOUT_SECONDS = 2;

  static final int COMMIT_TIMEOUT_SECONDS = 30;

  private static final int MAX_DETAIL = 200;

  private final Db db;
  private final Duration lease;

  /**
   * @param lease how long a claim or heartbeat keeps the unit
   */
  public LeaseRepository(Db db, Duration lease) {
    if (!lease.isPositive()) {
      throw new IllegalArgumentException("a lease must last some time, got " + lease);
    }
    this.db = db;
    this.lease = lease;
  }

  Duration duration() {
    return lease;
  }

  /**
   * Takes the first unit of the job that is pending or whose lease has run out, with a new epoch.
   * Never waits for another worker. Empty if there is no such unit now; units that others hold may
   * still come back.
   *
   * <p>Survives a short outage of the database. If a claim was stored but its answer was lost, that
   * unit becomes free again when the lease runs out.
   */
  public Optional<Lease> claim(long jobId, String workerId) {
    return db.retrying(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              UPDATE work_units
              SET owner = ?, lease_epoch = lease_epoch + 1,
                  lease_expires_at = now() + make_interval(secs => ?), state = 'leased',
                  updated_at = now()
              WHERE unit_id = (
                SELECT unit_id FROM work_units
                WHERE job_id = ?
                  AND (state = 'pending' OR (state = 'leased' AND lease_expires_at < now()))
                ORDER BY unit_id LIMIT 1
                FOR UPDATE SKIP LOCKED)
              RETURNING unit_id, job_id, log_id, start_idx, end_idx, done_upto, lease_epoch, owner
              """)) {
        s.setQueryTimeout(UNIT_TIMEOUT_SECONDS);
        s.setString(1, workerId);
        s.setDouble(2, seconds());
        s.setLong(3, jobId);
        try (ResultSet r = s.executeQuery()) {
          return r.next() ? Optional.of(lease(r)) : Optional.empty();
        }
      }
    });
  }

  private double seconds() {
    return lease.toMillis() / 1000.0;
  }

  private static Lease lease(ResultSet r) throws SQLException {
    return new Lease(
        r.getLong(1),
        r.getLong(2),
        r.getShort(3),
        r.getLong(4),
        r.getLong(5),
        r.getLong(6),
        r.getLong(7),
        r.getString(8));
  }

  /**
   * The unit of a live job for the entries {@code startIdx} (inclusive) to {@code endIdx}
   * (exclusive), held by this node. It has no expiry, so {@link #claim} never takes it. An existing
   * unit is returned with its progress, a missing one is created.
   */
  public Lease openLocal(long jobId, short logId, long startIdx, long endIdx) {
    return db.retrying(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              INSERT INTO work_units
                (job_id, log_id, start_idx, end_idx, done_upto, owner, lease_epoch, state)
              VALUES (?, ?, ?, ?, ?, ?, ?, 'leased')
              ON CONFLICT (job_id, log_id, start_idx) DO NOTHING
              """)) {
        s.setQueryTimeout(UNIT_TIMEOUT_SECONDS);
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
        s.setQueryTimeout(UNIT_TIMEOUT_SECONDS);
        s.setLong(1, jobId);
        s.setShort(2, logId);
        s.setLong(3, startIdx);
        try (ResultSet r = s.executeQuery()) {
          r.next();
          if (r.getLong(2) != endIdx) {
            throw new DbException(
                DbException.Reason.CONFLICTING_ROW,
                "unit " + r.getLong(1) + " ends at " + r.getLong(2) + ", not at " + endIdx);
          }
          // Always the local epoch, never the stored one: a unit that a worker has claimed must
          // stay fenced against this process.
          return new Lease(
              r.getLong(1), jobId, logId, startIdx, endIdx, r.getLong(3), LOCAL_EPOCH, LOCAL_OWNER);
        }
      }
    });
  }

  /** What a heartbeat did for one unit. */
  public enum Beat {
    /** The unit is kept for another lease from now on. */
    KEPT,
    /**
     * Nothing: another transaction has the row at the moment, for example a commit. While it does,
     * nobody can claim the unit; the next heartbeat tells more.
     */
    BUSY,
    /** Another worker has claimed the unit; the lease is lost for good. */
    LOST
  }

  /**
   * One heartbeat for all these leases, in one statement. It never waits for a row, so a slow
   * commit of one unit does not hold up the others.
   *
   * @return one result for each lease, in the same order
   */
  public List<Beat> heartbeat(List<Lease> held) {
    return db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              WITH held AS (
                SELECT * FROM unnest(?::bigint[], ?::bigint[], ?::text[])
                  WITH ORDINALITY AS h (unit_id, epoch, owner, nr)
              ), free AS (
                SELECT h.nr, u.unit_id
                FROM work_units u JOIN held h
                  ON h.unit_id = u.unit_id AND h.epoch = u.lease_epoch AND h.owner = u.owner
                FOR UPDATE OF u SKIP LOCKED
              ), kept AS (
                UPDATE work_units u
                SET lease_expires_at = now() + make_interval(secs => ?), updated_at = now()
                FROM free WHERE u.unit_id = free.unit_id
                RETURNING free.nr
              )
              SELECT kept.nr IS NOT NULL, u.unit_id IS NOT NULL
              FROM held h LEFT JOIN kept ON kept.nr = h.nr
                LEFT JOIN work_units u
                  ON h.unit_id = u.unit_id AND h.epoch = u.lease_epoch AND h.owner = u.owner
              ORDER BY h.nr
              """)) {
        s.setQueryTimeout(UNIT_TIMEOUT_SECONDS);
        s.setArray(1, c.createArrayOf("int8", held.stream().map(Lease::unitId).toArray()));
        s.setArray(2, c.createArrayOf("int8", held.stream().map(Lease::epoch).toArray()));
        s.setArray(3, c.createArrayOf("text", held.stream().map(Lease::owner).toArray()));
        s.setDouble(4, seconds());
        List<Beat> beats = new ArrayList<>();
        try (ResultSet r = s.executeQuery()) {
          while (r.next()) {
            beats.add(r.getBoolean(1) ? Beat.KEPT : r.getBoolean(2) ? Beat.BUSY : Beat.LOST);
          }
        }
        return beats;
      }
    });
  }

  /** Lets the next {@link #claim} take the unit at once. Does nothing if it is done or lost. */
  public void release(Lease l) {
    db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              UPDATE work_units SET lease_expires_at = now(), updated_at = now()
              WHERE unit_id = ? AND lease_epoch = ? AND state = 'leased'
              """)) {
        s.setQueryTimeout(UNIT_TIMEOUT_SECONDS);
        s.setLong(1, l.unitId());
        s.setLong(2, l.epoch());
        return s.executeUpdate();
      }
    });
  }

  /**
   * Moves the progress of the unit and stores what the entries in between gave, in one transaction.
   * The unit is done when the progress reaches its end.
   *
   * <p>The counts are added to the unit's row in {@code unit_audits}, whoever committed before, so
   * at the end processed + rejected must equal the size of the unit.
   *
   * <p>Repeated if the database is away for a short time. When the connection breaks during the
   * COMMIT nobody knows whether it was stored. If it was, the repetition finds the progress moved
   * already, by exactly this step and with the epoch still ours: nobody else can have done that, so
   * it counts as success.
   *
   * @param processed how many entries were matched; those in {@code rejected} are not among them
   * @param alerts as {@code JdbcAlertSink.onePerDomain} gives them; any that the job has already
   *     are left out
   * @param tileRoots the Merkle root of each tile in between, null for one that has none; or an
   *     empty list, and then an audit can never prove these tiles
   * @throws IllegalArgumentException if the progress would not move forward or leave the unit, or
   *     if there are roots for another number of tiles
   * @throws FencedCommitException if the unit has another epoch or progress by now; nothing was
   *     written, and trying again can never succeed
   */
  public void commit(
      Lease l,
      long oldDoneUpto,
      long newDoneUpto,
      long processed,
      List<AlertCandidate> alerts,
      List<Rejected> rejected,
      List<byte @Nullable []> tileRoots) {
    if (newDoneUpto <= oldDoneUpto || newDoneUpto > l.endIdx()) {
      throw new IllegalArgumentException(
          "progress from " + oldDoneUpto + " to " + newDoneUpto + " in " + l);
    }
    if (!tileRoots.isEmpty()
        && (long) tileRoots.size() * TileClient.FULL_WIDTH != newDoneUpto - oldDoneUpto) {
      throw new IllegalArgumentException(
          tileRoots.size() + " roots for " + oldDoneUpto + " to " + newDoneUpto);
    }
    AtomicBoolean maybeStored = new AtomicBoolean();
    RETRIES.call(
        () -> {
          try {
            return db.transaction(c -> {
              if (advance(c, l, oldDoneUpto, newDoneUpto)) {
                insertAlerts(c, l, alerts);
                insertRejected(c, l, rejected);
                count(c, l, newDoneUpto, processed, rejected);
                insertRoots(c, l, oldDoneUpto, tileRoots);
              } else if (maybeStored.get() && isAt(c, l, newDoneUpto)) {
                LOG.info("unit {}: the commit up to {} was stored", l.unitId(), newDoneUpto);
              } else {
                throw new FencedCommitException(l.unitId(), l.epoch());
              }
              return true;
            });
          } catch (DbException e) {
            if (e.reason() == DbException.Reason.COMMIT_UNKNOWN) {
              maybeStored.set(true);
            }
            throw e;
          }
        },
        DbErrors::isTransient);
  }

  /** Whether the unit had the epoch and the progress that were expected. */
  private static boolean advance(Connection c, Lease l, long oldDoneUpto, long newDoneUpto)
      throws SQLException {
    // Waits for a commit whose connection is gone but which the server still works on.
    try (PreparedStatement s =
        c.prepareStatement(
            """
            UPDATE work_units
            SET done_upto = ?, state = CASE WHEN ? = end_idx THEN 'done' ELSE 'leased' END,
                updated_at = now()
            WHERE unit_id = ? AND lease_epoch = ? AND done_upto = ?
            """)) {
      s.setQueryTimeout(COMMIT_TIMEOUT_SECONDS);
      s.setLong(1, newDoneUpto);
      s.setLong(2, newDoneUpto);
      s.setLong(3, l.unitId());
      s.setLong(4, l.epoch());
      s.setLong(5, oldDoneUpto);
      return s.executeUpdate() == 1;
    }
  }

  private static boolean isAt(Connection c, Lease l, long doneUpto) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "SELECT 1 FROM work_units WHERE unit_id = ? AND lease_epoch = ? AND done_upto = ?")) {
      s.setQueryTimeout(UNIT_TIMEOUT_SECONDS);
      s.setLong(1, l.unitId());
      s.setLong(2, l.epoch());
      s.setLong(3, doneUpto);
      try (ResultSet r = s.executeQuery()) {
        return r.next();
      }
    }
  }

  /** One row. That it cannot be there yet follows from the epoch and the progress checked above. */
  private static void insertRoots(
      Connection c, Lease l, long firstEntry, List<byte @Nullable []> tileRoots)
      throws SQLException {
    if (tileRoots.isEmpty()) {
      return;
    }
    try (PreparedStatement s =
        c.prepareStatement(
            "INSERT INTO tile_roots (unit_id, first_tile, roots) VALUES (?, ?, ?)")) {
      s.setQueryTimeout(COMMIT_TIMEOUT_SECONDS);
      s.setLong(1, l.unitId());
      s.setLong(2, firstEntry / TileClient.FULL_WIDTH);
      // As a byte[][]: the driver refuses byte[] in an Object[].
      s.setArray(3, c.createArrayOf("bytea", tileRoots.toArray(new byte[0][])));
      s.executeUpdate();
    }
  }

  /** The commit that reaches the end also fills in {@code range_size}. */
  private static void count(
      Connection c, Lease l, long newDoneUpto, long processed, List<Rejected> rejected)
      throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            """
            INSERT INTO unit_audits AS a (unit_id, processed, rejected, range_size)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (unit_id) DO UPDATE
            SET processed = a.processed + excluded.processed,
                rejected = a.rejected + excluded.rejected,
                range_size = excluded.range_size, audited_at = now()
            """)) {
      s.setQueryTimeout(COMMIT_TIMEOUT_SECONDS);
      s.setLong(1, l.unitId());
      s.setLong(2, processed);
      s.setLong(3, rejected.stream().mapToLong(Rejected::count).sum());
      s.setObject(4, newDoneUpto == l.endIdx() ? l.endIdx() - l.startIdx() : null, Types.BIGINT);
      s.executeUpdate();
    }
  }

  /**
   * Makes room for better alerts of detectors that keep one for each domain and day of the unit.
   * Only whoever holds the unit gets here, and the alerts come in index order, so at the end the
   * unit has the best score of each domain and the first entry with it, however many workers had
   * the unit and however large their commits were.
   */
  private static void deleteWorse(Connection c, Lease l, List<AlertCandidate> alerts)
      throws SQLException {
    if (alerts.isEmpty()) {
      return;
    }
    try (PreparedStatement s =
        c.prepareStatement(
            """
            DELETE FROM alerts
            WHERE registrable = ? AND job_id = ? AND detector = ? AND log_id = ?
              AND entry_idx >= ? AND entry_idx < ? AND ct_day IS NOT DISTINCT FROM ?::date
              AND score < ?
            """)) {
      s.setQueryTimeout(COMMIT_TIMEOUT_SECONDS);
      for (AlertCandidate a : alerts) {
        s.setString(1, a.registrable());
        s.setLong(2, l.jobId());
        s.setShort(3, a.detector());
        s.setShort(4, l.logId());
        s.setLong(5, l.startIdx());
        s.setLong(6, l.endIdx());
        s.setObject(7, a.ctDay());
        s.setFloat(8, (float) a.score());
        s.addBatch();
      }
      s.executeBatch();
    }
  }

  private static void insertAlerts(Connection c, Lease l, List<AlertCandidate> alerts)
      throws SQLException {
    if (alerts.isEmpty()) {
      return;
    }
    deleteWorse(c, l, alerts.stream().filter(a -> !a.isPerCertificate()).toList());
    try (PreparedStatement s =
        c.prepareStatement(
            """
            INSERT INTO alerts (job_id, leaf_hash, log_id, entry_idx, ct_time, ct_day, name,
                                skeleton, registrable, brand_id, match_type, span_start, span_end,
                                score, epoch, committed_by, detector)
            SELECT ?, ?, ?, ?, ?::timestamptz, n.ct_day, ?, ?, n.registrable, ?, ?, ?, ?, ?, ?, ?, n.detector
            FROM (VALUES (?::date, ?, ?::smallint)) AS n (ct_day, registrable, detector)
            WHERE ? OR NOT EXISTS (
              SELECT 1 FROM alerts a
              WHERE a.registrable = n.registrable AND a.job_id = ? AND a.detector = n.detector
                AND a.log_id = ? AND a.entry_idx >= ? AND a.entry_idx < ?
                AND a.ct_day IS NOT DISTINCT FROM n.ct_day)
            ON CONFLICT DO NOTHING
            """)) {
      s.setQueryTimeout(COMMIT_TIMEOUT_SECONDS);
      for (AlertCandidate a : alerts) {
        s.setLong(1, l.jobId());
        s.setBytes(2, a.leafHash());
        s.setShort(3, l.logId());
        s.setLong(4, a.entryIndex());
        s.setObject(5, a.ctTime());
        s.setString(6, a.name());
        s.setString(7, a.skeleton().equals(a.name()) ? null : a.skeleton());
        s.setInt(8, a.brandId());
        Match match = a.match();
        s.setObject(9, match == null ? null : MatchCodes.code(match.type()), Types.SMALLINT);
        s.setObject(10, match == null ? null : (short) a.spanStart(), Types.SMALLINT);
        s.setObject(11, match == null ? null : (short) a.spanEnd(), Types.SMALLINT);
        s.setFloat(12, (float) a.score());
        s.setLong(13, l.epoch());
        s.setString(14, l.owner());
        s.setObject(15, a.ctDay());
        s.setString(16, a.registrable());
        s.setShort(17, a.detector());
        s.setBoolean(18, a.isPerCertificate());
        s.setLong(19, l.jobId());
        s.setShort(20, l.logId());
        s.setLong(21, l.startIdx());
        s.setLong(22, l.endIdx());
        s.addBatch();
      }
      s.executeBatch();
    }
  }

  /** One row for every entry index. */
  private static void insertRejected(Connection c, Lease l, List<Rejected> rejected)
      throws SQLException {
    if (rejected.isEmpty()) {
      return;
    }
    try (PreparedStatement s =
        c.prepareStatement(
            """
            INSERT INTO rejected_entries (job_id, log_id, entry_idx, reason, detail)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """)) {
      s.setQueryTimeout(COMMIT_TIMEOUT_SECONDS);
      for (Rejected r : rejected) {
        String detail = storable(r.detail());
        for (int i = 0; i < r.count(); i++) {
          s.setLong(1, l.jobId());
          s.setShort(2, l.logId());
          s.setLong(3, r.entryIndex() + i);
          s.setShort(4, code(r.reason()));
          s.setString(5, detail);
          s.addBatch();
        }
      }
      s.executeBatch();
    }
  }

  /** Text that PostgreSQL accepts: no NUL, no half surrogate pairs, at most 200 characters. */
  private static String storable(String s) {
    // The round trip through UTF-8 replaces unpaired surrogates.
    return new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
        .codePoints()
        .filter(ch -> ch != 0)
        .limit(MAX_DETAIL)
        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
        .toString();
  }

  // The codes are stored (see V2__alerts.sql): never change one.

  private static short code(MalformedEntryException.Reason reason) {
    return switch (reason) {
      case TRUNCATED -> 1;
      case BAD_ENTRY_TYPE -> 2;
      case OVERSIZED -> 3;
      case BAD_LENGTH -> 4;
      case BAD_CERTIFICATE -> 5;
      case BAD_DER -> 6;
      case TOO_MANY_NAMES -> 7;
    };
  }
}
