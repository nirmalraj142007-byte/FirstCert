package firstcert.app.db;

import com.google.common.net.InternetDomainName;
import firstcert.app.eval.DomainRanking.Place;
import firstcert.core.match.MatchType;
import firstcert.core.normalize.Normalizer;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Reads alerts for the API. Thread-safe. */
public final class AlertQueries {
  private static final int TIMEOUT_SECONDS = 5;
  private static final int FETCH_SIZE = 500;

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
      short detector,
      byte[] leafHash,
      String log,
      long entryIndex,
      @Nullable Instant ctTime,
      String name,
      @Nullable String skeleton,
      String registrable,
      @Nullable String brand,
      @Nullable MatchType matchType,
      @Nullable Integer spanStart,
      @Nullable Integer spanEnd,
      @Nullable Float score) {}

  /** The newest job that has alerts of a detector for a day; no more come if it is finished. */
  public record DayJob(LocalDate day, short detector, long job, boolean finished) {}

  /** What a ranking is about. */
  public record RankingKey(LocalDate day, short detector, long job) {}

  /**
   * One registrable domain in the ranking of a day, with its best alert.
   *
   * @param place from 1 on
   * @param key what the order is by
   */
  public record Placed(int place, Place key, AlertRow alert) {}

  /**
   * The first domains of a day in the order of the evaluation.
   *
   * @param own the first ones without those below a hosting service, with places of their own
   * @param finished whether the job was finished, so that this stays as it is
   */
  public record Ranking(List<Placed> all, List<Placed> own, boolean finished) {}

  /**
   * How much a detector has for a day.
   *
   * @param rows stored alerts
   * @param domains different registrable domains among them
   * @param finished whether the job was finished, so that this stays as it is
   */
  public record DayCount(
      LocalDate day, short detector, long job, long rows, long domains, boolean finished) {}

  private static final String COLUMNS =
      """
      a.alert_id, a.detector, a.leaf_hash, l.name, a.entry_idx, a.ct_time, a.name, a.skeleton,
      a.registrable, b.label, a.match_type, a.span_start, a.span_end, a.score
      """;

  private static final String FROM =
      """
      JOIN jobs j ON j.job_id = a.job_id
      LEFT JOIN brands b ON b.watchlist_sha = j.watchlist_sha AND b.brand_id = a.brand_id
      JOIN logs l ON l.log_id = a.log_id
      """;

  private static final String BY_ID =
      "SELECT " + COLUMNS + " FROM alerts a " + FROM + " WHERE a.alert_id = ?";

  // Among the alerts of a domain with the same score the first entry, as in DomainRanking.
  private static final String RANKING =
      "SELECT "
          + COLUMNS
          + """
          FROM (SELECT DISTINCT ON (registrable) * FROM alerts
                WHERE job_id = ? AND detector = ? AND ct_day = ? AND score IS NOT NULL
                ORDER BY registrable, score DESC, log_id, entry_idx, name, brand_id) a
          """
          + FROM
          + " ORDER BY a.score DESC, sha256(convert_to(? || a.registrable, 'UTF8'))";

  // For each day and detector the jobs from the newest on until one has an alert, by the index.
  private static final String JOBS =
      """
      SELECT g.day::date, d.detector, n.job_id, n.finished
      FROM generate_series(?::date, ?::date, interval '1 day') AS g (day)
      CROSS JOIN generate_series(0, 3) AS d (detector)
      CROSS JOIN LATERAL (
        SELECT j.job_id, j.finished_at IS NOT NULL AS finished FROM jobs j
        WHERE EXISTS (SELECT 1 FROM alerts x
                      WHERE x.job_id = j.job_id AND x.detector = d.detector::smallint
                        AND x.ct_day = g.day::date)
        ORDER BY j.job_id DESC LIMIT 1) n
      ORDER BY 1, 2
      """;

  private final Db db;

  public AlertQueries(Db db) {
    this.db = db;
  }

  private interface Query<T> {
    T read(PreparedStatement s) throws SQLException;
  }

  private <T> T query(String sql, Query<T> query) {
    return db.transaction(c -> {
      try (PreparedStatement s = c.prepareStatement(sql)) {
        s.setQueryTimeout(TIMEOUT_SECONDS);
        return query.read(s);
      }
    });
  }

  /**
   * Which job answers for each of these days and detectors; those without alerts are left out.
   *
   * @throws DbException if the database cannot answer
   */
  public List<DayJob> jobs(LocalDate from, LocalDate to) {
    return query(
        JOBS,
        s -> {
          s.setObject(1, from);
          s.setObject(2, to);
          List<DayJob> jobs = new ArrayList<>();
          try (ResultSet r = s.executeQuery()) {
            while (r.next()) {
              jobs.add(
                  new DayJob(
                      r.getObject(1, LocalDate.class),
                      r.getShort(2),
                      r.getLong(3),
                      r.getBoolean(4)));
            }
          }
          return jobs;
        });
  }

  /**
   * The first {@code k} registrable domains, and the first {@code k} own ones: one place for each
   * by its best score, equal scores by the hash of docs/eval_rules.md.
   *
   * @throws DbException if the database cannot answer
   */
  public Ranking ranking(RankingKey of, int k) {
    // Before the alerts: a job that is finished now has all of them.
    boolean finished =
        query(
            "SELECT 1 FROM jobs WHERE job_id = ? AND finished_at IS NOT NULL",
            s -> {
              s.setLong(1, of.job());
              try (ResultSet r = s.executeQuery()) {
                return r.next();
              }
            });
    return query(
        RANKING,
        s -> {
          s.setLong(1, of.job());
          s.setShort(2, of.detector());
          s.setObject(3, of.day());
          s.setString(4, Place.TIE_BREAK);
          s.setFetchSize(FETCH_SIZE);
          List<Placed> all = new ArrayList<>();
          List<Placed> own = new ArrayList<>();
          try (ResultSet r = s.executeQuery()) {
            while ((all.size() < k || own.size() < k) && r.next()) {
              AlertRow a = row(r);
              Place key = Place.of(a.registrable(), r.getFloat(14));
              if (all.size() < k) {
                all.add(new Placed(all.size() + 1, key, a));
              }
              if (own.size() < k && isOwn(a.registrable())) {
                own.add(new Placed(own.size() + 1, key, a));
              }
            }
          }
          return new Ranking(List.copyOf(all), List.copyOf(own), finished);
        });
  }

  /** Whether the domain is not one below a hosting service such as vercel.app. */
  private static boolean isOwn(String registrable) {
    return !InternetDomainName.isValid(registrable) || !Normalizer.isPrivateSuffix(registrable);
  }

  /** Counts all alerts of a day. */
  public DayCount count(DayJob of) {
    return query(
        """
        SELECT count(*), count(DISTINCT registrable) FROM alerts
        WHERE job_id = ? AND detector = ? AND ct_day = ?
        """,
        s -> {
          s.setLong(1, of.job());
          s.setShort(2, of.detector());
          s.setObject(3, of.day());
          try (ResultSet r = s.executeQuery()) {
            r.next();
            return new DayCount(
                of.day(), of.detector(), of.job(), r.getLong(1), r.getLong(2), of.finished());
          }
        });
  }

  /** One alert by its id. */
  public Optional<AlertRow> byId(long id) {
    return query(
        BY_ID,
        s -> {
          s.setLong(1, id);
          try (ResultSet r = s.executeQuery()) {
            return r.next() ? Optional.of(row(r)) : Optional.empty();
          }
        });
  }

  /**
   * Checks that the database answers.
   *
   * @throws DbException if it does not
   */
  public void ping() {
    query("SELECT 1", PreparedStatement::execute);
  }

  private static AlertRow row(ResultSet r) throws SQLException {
    float score = r.getFloat(14);
    boolean unscored = r.wasNull();
    short type = r.getShort(11);
    boolean withoutBrand = r.wasNull();
    OffsetDateTime time = r.getObject(6, OffsetDateTime.class);
    return new AlertRow(
        r.getLong(1),
        r.getShort(2),
        r.getBytes(3),
        r.getString(4),
        r.getLong(5),
        time == null ? null : time.toInstant(),
        r.getString(7),
        r.getString(8),
        r.getString(9),
        r.getString(10),
        withoutBrand ? null : MatchCodes.type(type),
        withoutBrand ? null : r.getInt(12),
        withoutBrand ? null : r.getInt(13),
        unscored ? null : score);
  }
}
