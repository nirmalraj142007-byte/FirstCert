package firstcert.app.pipeline;

import firstcert.app.db.Db;
import firstcert.app.db.FencedCommitException;
import firstcert.app.db.MatchCodes;
import firstcert.app.db.WorkUnit;
import firstcert.core.match.Match;
import firstcert.ct.MalformedEntryException;
import firstcert.ct.TileClient;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Writes the results of one work unit to PostgreSQL, every four tiles in index order.
 *
 * <p>Progress and alerts are committed together, and only while the unit still has the lease epoch
 * and the progress this sink knows. So {@code done_upto} never passes an entry whose alerts are
 * missing, and a process that lost the unit cannot write any more. For one run over the rest of the
 * unit.
 */
public final class JdbcAlertSink implements AlertSink {
  /** Tiles per transaction: 1,024 entries. */
  static final int COMMIT_TILES = 4;

  /**
   * Tiles from the first uncommitted one on that may be in work. More than the pipeline normally
   * holds (queue, fetches and workers), so it only matters when one tile is late.
   */
  static final int WINDOW_TILES = 2 * Pipeline.QUEUE_TILES;

  private static final int MAX_DETAIL = 200;

  /** 9999-12-31T23:59:59.999Z. */
  private static final long MAX_MILLIS = 253_402_300_799_999L;

  /** Which alert of a certificate, brand and domain is kept; must not depend on thread timing. */
  private static final Comparator<AlertCandidate> PREFERENCE =
      Comparator.comparingDouble(AlertCandidate::score)
          .reversed()
          .thenComparing(
              AlertCandidate::match,
              Comparator.nullsLast(
                  Comparator.comparing(Match::type).thenComparingInt(Match::distance)))
          .thenComparingLong(AlertCandidate::entryIndex)
          .thenComparing(
              AlertCandidate::match,
              Comparator.nullsLast(
                  Comparator.comparingInt(Match::labelIndex).thenComparingInt(Match::start)))
          .thenComparing(AlertCandidate::name)
          .thenComparing(
              AlertCandidate::match, Comparator.nullsLast(Comparator.comparingInt(Match::end)));

  private final Db db;
  private final WorkUnit unit;
  private final double scoreFloor;
  private final TileSequencer tiles;

  /**
   * @param unit its {@code doneUpto} is where the run must start
   * @param scoreFloor alerts with a lower score are not stored
   */
  public JdbcAlertSink(Db db, WorkUnit unit, double scoreFloor) {
    if (unit.doneUpto() % TileClient.FULL_WIDTH != 0) {
      throw new IllegalArgumentException("done_upto is inside a tile: " + unit);
    }
    this.db = db;
    this.unit = unit;
    this.scoreFloor = scoreFloor;
    this.tiles =
        new TileSequencer(
            unit.doneUpto() / TileClient.FULL_WIDTH, WINDOW_TILES, COMMIT_TILES, this::commit);
  }

  @Override
  public void reserve(long tileIndex) throws InterruptedException {
    tiles.reserve(tileIndex);
  }

  /**
   * Commits the tile's group if this was the last tile missing.
   *
   * @throws FencedCommitException if the unit is no longer this process's; the caller drops it
   */
  @Override
  public void accept(TileResult tile) {
    int total = tile.entries() + tile.rejectedEntries();
    if (total != TileClient.FULL_WIDTH) {
      throw new IllegalStateException("tile " + tile.tileIndex() + " has " + total + " entries");
    }
    tiles.add(tile);
  }

  @Override
  public void finish() {
    tiles.finish();
  }

  private void commit(List<TileResult> group) {
    long from = group.getFirst().tileIndex() * TileClient.FULL_WIDTH;
    commit(
        from,
        from + (long) group.size() * TileClient.FULL_WIDTH,
        group.stream().flatMap(t -> t.alerts().stream()).toList(),
        group.stream().flatMap(t -> t.rejected().stream()).toList());
  }

  /** One transaction: moves the progress and stores what the entries in between gave. */
  void commit(
      long oldDoneUpto, long newDoneUpto, List<AlertCandidate> alerts, List<Rejected> rejected) {
    db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              UPDATE work_units SET done_upto = ?, updated_at = now()
              WHERE unit_id = ? AND lease_epoch = ? AND done_upto = ?
              """)) {
        s.setLong(1, newDoneUpto);
        s.setLong(2, unit.unitId());
        s.setLong(3, unit.epoch());
        s.setLong(4, oldDoneUpto);
        if (s.executeUpdate() == 0) {
          throw new FencedCommitException(unit, oldDoneUpto);
        }
      }
      insertAlerts(c, onePerDomain(alerts.stream().filter(a -> a.score() >= scoreFloor).toList()));
      insertRejected(c, rejected);
      return true;
    });
  }

  /** As the key of the table, within one job and detector. */
  private record Key(ByteBuffer leafHash, int brandId, String registrable) {}

  /**
   * One alert per certificate, brand and registrable domain, which can match in several names and
   * ways. Keeps the highest score, then EXACT over TYPO over APPROX, then the smallest distance,
   * the lowest label index, the lowest start and the first name in alphabetical order. Alerts
   * without a brand count as one brand.
   */
  public static Collection<AlertCandidate> onePerDomain(List<AlertCandidate> alerts) {
    Map<Key, AlertCandidate> kept = new LinkedHashMap<>();
    alerts.stream()
        .sorted(PREFERENCE)
        .forEach(a ->
            kept.putIfAbsent(
                new Key(ByteBuffer.wrap(a.leafHash()), a.brandId(), a.registrable()), a));
    return kept.values();
  }

  private void insertAlerts(Connection c, Collection<AlertCandidate> alerts) throws SQLException {
    if (alerts.isEmpty()) {
      return;
    }
    try (PreparedStatement s =
        c.prepareStatement(
            """
            INSERT INTO alerts (job_id, leaf_hash, log_id, entry_idx, ct_time, ct_day, name,
                                skeleton, registrable, brand_id, match_type, span_start, span_end,
                                score, epoch, committed_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """)) {
      for (AlertCandidate a : alerts) {
        OffsetDateTime time = ctTime(a.ctTimeMillis());
        s.setLong(1, unit.jobId());
        s.setBytes(2, a.leafHash());
        s.setShort(3, unit.logId());
        s.setLong(4, a.entryIndex());
        s.setObject(5, time);
        s.setObject(6, time == null ? null : time.toLocalDate());
        s.setString(7, a.name());
        s.setString(8, a.skeleton().equals(a.name()) ? null : a.skeleton());
        s.setString(9, a.registrable());
        s.setInt(10, a.brandId());
        Match match = a.match();
        s.setObject(11, match == null ? null : MatchCodes.code(match.type()), Types.SMALLINT);
        s.setObject(12, match == null ? null : (short) a.spanStart(), Types.SMALLINT);
        s.setObject(13, match == null ? null : (short) a.spanEnd(), Types.SMALLINT);
        s.setFloat(14, (float) a.score());
        s.setLong(15, unit.epoch());
        s.setString(16, unit.owner());
        s.addBatch();
      }
      s.executeBatch();
    }
  }

  /** The log chooses the time freely, and PostgreSQL cannot store every 64-bit value. */
  private static @Nullable OffsetDateTime ctTime(long millis) {
    return millis < 0 || millis > MAX_MILLIS
        ? null
        : Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC);
  }

  /** One row for every entry index. */
  private void insertRejected(Connection c, List<Rejected> rejected) throws SQLException {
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
      for (Rejected r : rejected) {
        String detail = storable(r.detail());
        for (int i = 0; i < r.count(); i++) {
          s.setLong(1, unit.jobId());
          s.setShort(2, unit.logId());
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
  static String storable(String s) {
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
