package firstcert.app.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Reads jobs and their units for the cluster page. Thread-safe. */
public final class ClusterQueries {
  private static final int TIMEOUT_SECONDS = 2;

  /**
   * One unit as the database has it.
   *
   * @param state that of the table, or {@code expired} for a lease that has run out
   * @param beat the last heartbeat or commit under a lease; null without a lease
   * @param complete done, with every entry counted exactly once
   * @param rootOk the verdict of the last audit; null if there is none
   */
  public record UnitRow(
      long id,
      String log,
      long start,
      long end,
      long doneUpto,
      @Nullable String owner,
      long epoch,
      String state,
      @Nullable Instant beat,
      long rejected,
      boolean complete,
      @Nullable Boolean rootOk,
      @Nullable Instant auditedAt) {}

  /**
   * One job at one moment.
   *
   * @param at the time of the database, which also decides whether a lease has expired
   */
  public record JobRow(
      long id,
      String kind,
      String env,
      Instant createdAt,
      @Nullable Instant finishedAt,
      Instant at,
      List<UnitRow> units) {}

  private final Db db;

  public ClusterQueries(Db db) {
    this.db = db;
  }

  /** The newest job, if there is any. */
  public Optional<Long> newestJob() {
    return number("SELECT max(job_id) FROM jobs");
  }

  /** The newest job that an audit has given a verdict on. */
  public Optional<Long> lastAuditedJob() {
    return number(
        """
        SELECT max(u.job_id) FROM work_units u JOIN unit_audits a USING (unit_id)
        WHERE a.root_ok IS NOT NULL
        """);
  }

  private Optional<Long> number(String sql) {
    return db.transaction(c -> {
      try (PreparedStatement s = c.prepareStatement(sql)) {
        s.setQueryTimeout(TIMEOUT_SECONDS);
        try (ResultSet r = s.executeQuery()) {
          r.next();
          long value = r.getLong(1);
          return r.wasNull() ? Optional.empty() : Optional.of(value);
        }
      }
    });
  }

  /** A job with all its units, ordered by their ids; empty if there is no such job. */
  public Optional<JobRow> job(long id) {
    return db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              "SELECT kind, env, created_at, finished_at, now() FROM jobs WHERE job_id = ?")) {
        s.setQueryTimeout(TIMEOUT_SECONDS);
        s.setLong(1, id);
        try (ResultSet r = s.executeQuery()) {
          if (!r.next()) {
            return Optional.empty();
          }
          return Optional.of(
              new JobRow(
                  id,
                  r.getString(1),
                  r.getString(2),
                  r.getObject(3, OffsetDateTime.class).toInstant(),
                  instant(r, 4),
                  r.getObject(5, OffsetDateTime.class).toInstant(),
                  units(c, id)));
        }
      }
    });
  }

  private static List<UnitRow> units(Connection c, long job) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            """
            SELECT u.unit_id, l.name, u.start_idx, u.end_idx, u.done_upto, u.owner, u.lease_epoch,
              CASE WHEN u.state = 'leased' AND u.lease_expires_at < now()
                   THEN 'expired' ELSE u.state END,
              CASE WHEN u.lease_expires_at IS NOT NULL THEN u.updated_at END,
              coalesce(a.rejected, 0),
              coalesce(u.state = 'done' AND u.done_upto = u.end_idx
                AND a.processed + a.rejected = u.end_idx - u.start_idx
                AND a.range_size = u.end_idx - u.start_idx, false),
              a.root_ok, CASE WHEN a.root_ok IS NOT NULL THEN a.audited_at END
            FROM work_units u JOIN logs l USING (log_id) LEFT JOIN unit_audits a USING (unit_id)
            WHERE u.job_id = ? ORDER BY u.unit_id
            """)) {
      s.setQueryTimeout(TIMEOUT_SECONDS);
      s.setLong(1, job);
      try (ResultSet r = s.executeQuery()) {
        List<UnitRow> units = new ArrayList<>();
        while (r.next()) {
          units.add(
              new UnitRow(
                  r.getLong(1),
                  r.getString(2),
                  r.getLong(3),
                  r.getLong(4),
                  r.getLong(5),
                  r.getString(6),
                  r.getLong(7),
                  r.getString(8),
                  instant(r, 9),
                  r.getLong(10),
                  r.getBoolean(11),
                  r.getObject(12, Boolean.class),
                  instant(r, 13)));
        }
        return List.copyOf(units);
      }
    }
  }

  private static @Nullable Instant instant(ResultSet r, int column) throws SQLException {
    OffsetDateTime time = r.getObject(column, OffsetDateTime.class);
    return time == null ? null : time.toInstant();
  }
}
