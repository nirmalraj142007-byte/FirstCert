package firstcert.app.db;

import firstcert.core.match.MatchType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Reads alerts for the API. Thread-safe. */
public final class AlertQueries {
  private static final int TIMEOUT_SECONDS = 5;

  /**
   * One stored alert.
   *
   * @param brand null for a name that is suspicious without a brand; then there is no match type
   *     and no span either
   * @param spanStart offset into {@code skeleton}, or into {@code name} when that is null
   * @param score null in jobs from before alerts were scored
   */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  public record AlertRow(
      long id,
      byte[] leafHash,
      String log,
      long entryIndex,
      Instant ctTime,
      String name,
      @Nullable String skeleton,
      String registrable,
      @Nullable String brand,
      @Nullable MatchType matchType,
      @Nullable Integer spanStart,
      @Nullable Integer spanEnd,
      @Nullable Float score) {}

  // The job is the newest one that has alerts on the day, not simply the newest job.
  private static final String BY_DAY =
      """
      SELECT a.alert_id, a.leaf_hash, l.name, a.entry_idx, a.ct_time, a.name, a.skeleton,
             a.registrable, b.label, a.match_type, a.span_start, a.span_end, a.score
      FROM alerts a
      JOIN jobs j ON j.job_id = a.job_id
      LEFT JOIN brands b ON b.watchlist_sha = j.watchlist_sha AND b.brand_id = a.brand_id
      JOIN logs l ON l.log_id = a.log_id
      WHERE a.job_id = (
              SELECT n.job_id FROM jobs n
              WHERE EXISTS (SELECT 1 FROM alerts x
                            WHERE x.job_id = n.job_id AND x.detector = 0 AND x.ct_day = ?)
              ORDER BY n.job_id DESC LIMIT 1)
        AND a.detector = 0 AND a.ct_day = ?
      ORDER BY a.score DESC, a.alert_id
      LIMIT ?
      """;

  private final Db db;

  public AlertQueries(Db db) {
    this.db = db;
  }

  /**
   * The alerts of FirstCert's own detector for one UTC day, from the newest job that has any.
   *
   * @throws DbException if the database cannot answer
   */
  public List<AlertRow> byDay(LocalDate day, int limit) {
    return db.transaction(c -> {
      try (PreparedStatement s = c.prepareStatement(BY_DAY)) {
        s.setQueryTimeout(TIMEOUT_SECONDS);
        s.setObject(1, day);
        s.setObject(2, day);
        s.setInt(3, limit);
        try (ResultSet r = s.executeQuery()) {
          List<AlertRow> rows = new ArrayList<>();
          while (r.next()) {
            rows.add(row(r));
          }
          return rows;
        }
      }
    });
  }

  /**
   * Checks that the database answers.
   *
   * @throws DbException if it does not
   */
  public void ping() {
    db.transaction(c -> {
      try (PreparedStatement s = c.prepareStatement("SELECT 1")) {
        s.setQueryTimeout(TIMEOUT_SECONDS);
        return s.execute();
      }
    });
  }

  private static AlertRow row(ResultSet r) throws SQLException {
    float score = r.getFloat(13);
    boolean unscored = r.wasNull();
    short type = r.getShort(10);
    boolean withoutBrand = r.wasNull();
    return new AlertRow(
        r.getLong(1),
        r.getBytes(2),
        r.getString(3),
        r.getLong(4),
        r.getObject(5, OffsetDateTime.class).toInstant(),
        r.getString(6),
        r.getString(7),
        r.getString(8),
        r.getString(9),
        withoutBrand ? null : MatchCodes.type(type),
        withoutBrand ? null : r.getInt(11),
        withoutBrand ? null : r.getInt(12),
        unscored ? null : score);
  }
}
