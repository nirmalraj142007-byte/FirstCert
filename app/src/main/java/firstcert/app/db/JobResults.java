package firstcert.app.db;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** What a replay job has stored, and whether two jobs have stored the same. Thread-safe. */
public final class JobResults {
  private static final int FETCH_SIZE = 5_000;

  private final Db db;

  public JobResults(Db db) {
    this.db = db;
  }

  /**
   * The entries of one log that a job covers.
   *
   * @param from the first entry
   * @param to the end, exclusive
   */
  public record Range(String log, long from, long to) {}

  /**
   * What a job was made for. Two jobs can be compared if these are equal.
   *
   * @param ranges ordered by log
   */
  public record Scope(
      List<Range> ranges, String watchlistSha256, String scorerSha256, String detectors) {}

  /** The scope of a job; empty if there is no such job or it was never scored. */
  public Optional<Scope> scope(long job) {
    return db.transaction(c -> {
      List<Range> ranges = new ArrayList<>();
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT l.name, min(u.start_idx), max(u.end_idx)
              FROM work_units u JOIN logs l USING (log_id)
              WHERE u.job_id = ? GROUP BY l.name ORDER BY l.name COLLATE "C"
              """)) {
        s.setLong(1, job);
        try (ResultSet r = s.executeQuery()) {
          while (r.next()) {
            ranges.add(new Range(r.getString(1), r.getLong(2), r.getLong(3)));
          }
        }
      }
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT encode(watchlist_sha, 'hex'), encode(scorer_sha, 'hex'), detectors
              FROM jobs WHERE job_id = ? AND scorer_sha IS NOT NULL
              """)) {
        s.setLong(1, job);
        try (ResultSet r = s.executeQuery()) {
          return r.next() && !ranges.isEmpty()
              ? Optional.of(
                  new Scope(List.copyOf(ranges), r.getString(1), r.getString(2), r.getString(3)))
              : Optional.empty();
        }
      }
    });
  }

  /**
   * SHA-256 over the keys of the alerts of a job.
   *
   * @param hex equal for two jobs exactly if they have the same keys
   */
  public record Digest(String hex, long alerts) {}

  /**
   * The digest over (detector, leaf_hash, brand_id, registrable), sorted by these. Each row gives
   * the detector (2 bytes), brand (4), the lengths of leaf hash and domain (4 each), all big
   * endian, and then the hash and the domain in UTF-8, so that no two sets give the same input.
   */
  public Digest digest(long job) {
    return db.transaction(c -> {
      MessageDigest sha = sha256();
      long alerts = 0;
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT detector, leaf_hash, brand_id, registrable FROM alerts WHERE job_id = ?
              ORDER BY detector, leaf_hash, brand_id, registrable COLLATE "C"
              """)) {
        s.setFetchSize(FETCH_SIZE);
        s.setLong(1, job);
        try (ResultSet r = s.executeQuery()) {
          while (r.next()) {
            byte[] leaf = r.getBytes(2);
            byte[] domain = r.getString(4).getBytes(StandardCharsets.UTF_8);
            sha.update(
                ByteBuffer.allocate(14 + leaf.length + domain.length)
                    .putShort(r.getShort(1))
                    .putInt(r.getInt(3))
                    .putInt(leaf.length)
                    .putInt(domain.length)
                    .put(leaf)
                    .put(domain)
                    .array());
            alerts++;
          }
        }
      }
      return new Digest(HexFormat.of().formatHex(sha.digest()), alerts);
    });
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 missing from the JDK", e);
    }
  }

  /**
   * Whether every entry of a job is accounted for.
   *
   * @param openUnits units that are not done up to their end
   * @param badAudits units whose processed and rejected entries are not together their size
   * @param entries the size of all units
   */
  public record Audit(
      long units, long openUnits, long badAudits, long entries, long processed, long rejected) {
    /** Whether all units are done and all entries counted exactly once. */
    public boolean ok() {
      return units > 0 && openUnits == 0 && badAudits == 0 && processed + rejected == entries;
    }
  }

  /** Compares the units of a job with {@code unit_audits}. */
  public Audit audit(long job) {
    return db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT count(*),
                count(*) FILTER (WHERE u.state <> 'done' OR u.done_upto <> u.end_idx),
                count(*) FILTER (WHERE a.processed + a.rejected
                                         IS DISTINCT FROM u.end_idx - u.start_idx
                                   OR a.range_size IS DISTINCT FROM u.end_idx - u.start_idx),
                coalesce(sum(u.end_idx - u.start_idx), 0),
                coalesce(sum(a.processed), 0), coalesce(sum(a.rejected), 0)
              FROM work_units u LEFT JOIN unit_audits a USING (unit_id)
              WHERE u.job_id = ?
              """)) {
        s.setLong(1, job);
        try (ResultSet r = s.executeQuery()) {
          r.next();
          return new Audit(
              r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6));
        }
      }
    });
  }

  /**
   * How the alerts of a job differ from those of a reference job.
   *
   * @param missing keys that only the reference has
   * @param extra keys that only the job has
   * @param changed keys of both with another name or score
   */
  public record Difference(long missing, long extra, long changed) {
    public boolean none() {
      return missing == 0 && extra == 0 && changed == 0;
    }
  }

  /** Compares the alerts of two jobs by their keys, names and scores. */
  public Difference compare(long reference, long job) {
    return db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT count(*) FILTER (WHERE b.alert_id IS NULL),
                count(*) FILTER (WHERE a.alert_id IS NULL),
                count(*) FILTER (WHERE a.alert_id IS NOT NULL AND b.alert_id IS NOT NULL
                  AND (a.name IS DISTINCT FROM b.name OR a.score IS DISTINCT FROM b.score))
              FROM (SELECT * FROM alerts WHERE job_id = ?) a
              FULL JOIN (SELECT * FROM alerts WHERE job_id = ?) b
                USING (detector, leaf_hash, brand_id, registrable)
              """)) {
        s.setLong(1, reference);
        s.setLong(2, job);
        try (ResultSet r = s.executeQuery()) {
          r.next();
          return new Difference(r.getLong(1), r.getLong(2), r.getLong(3));
        }
      }
    });
  }

  /**
   * How many different registrable domains a detector has stored for a day.
   *
   * @param day UTC; null for certificates whose log gave an impossible time
   */
  public record DayDomains(@Nullable LocalDate day, short detector, long domains) {}

  /** For every day and detector of a job that has any alert. */
  public List<DayDomains> domains(long job) {
    return db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT ct_day, detector, count(DISTINCT registrable) FROM alerts
              WHERE job_id = ? GROUP BY 1, 2 ORDER BY 1, 2
              """)) {
        s.setLong(1, job);
        List<DayDomains> days = new ArrayList<>();
        try (ResultSet r = s.executeQuery()) {
          while (r.next()) {
            days.add(new DayDomains(r.getObject(1, LocalDate.class), r.getShort(2), r.getLong(3)));
          }
        }
        return days;
      }
    });
  }
}
