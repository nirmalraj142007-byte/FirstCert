package firstcert.app.pipeline;

import firstcert.app.coord.Lease;
import firstcert.app.coord.LeaseRepository;
import firstcert.app.db.FencedCommitException;
import firstcert.core.match.Match;
import firstcert.ct.TileClient;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * Hands the results of one work unit to {@link LeaseRepository#commit}, every four tiles in index
 * order: the best alert of each certificate, brand and domain, if it reaches the score floor.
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

  private final LeaseRepository leases;
  private final Lease unit;
  private final Predicate<AlertCandidate> stored;
  private final Runnable committed;
  private final TileSequencer tiles;

  /** When the tiles that are not committed yet were asked for. */
  private final Map<Long, Long> startedNanos = new ConcurrentHashMap<>();

  /** One time for each commit. The sequencer lets only one thread commit at a time. */
  private final List<Long> batchNanos = new ArrayList<>();

  /**
   * @param unit its {@code doneUpto} is where the run must start
   * @param stored whether an alert reaches the floor of its detector
   * @param committed called after every commit
   */
  public JdbcAlertSink(
      LeaseRepository leases, Lease unit, Predicate<AlertCandidate> stored, Runnable committed) {
    if (unit.doneUpto() % TileClient.FULL_WIDTH != 0) {
      throw new IllegalArgumentException("done_upto is inside a tile: " + unit);
    }
    this.leases = leases;
    this.unit = unit;
    this.stored = stored;
    this.committed = committed;
    this.tiles =
        new TileSequencer(
            unit.doneUpto() / TileClient.FULL_WIDTH,
            unit.endIdx() / TileClient.FULL_WIDTH,
            WINDOW_TILES,
            COMMIT_TILES,
            this::commit);
  }

  @Override
  public void reserve(long tileIndex) throws InterruptedException {
    tiles.reserve(tileIndex);
    startedNanos.put(tileIndex, System.nanoTime());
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
        group.stream().mapToLong(TileResult::entries).sum(),
        group.stream().flatMap(t -> t.alerts().stream()).toList(),
        group.stream().flatMap(t -> t.rejected().stream()).toList(),
        group.stream().map(TileResult::root).toList());
    committed.run();
    long now = System.nanoTime();
    long longest = 0;
    for (TileResult t : group) {
      Long started = startedNanos.remove(t.tileIndex());
      longest = Math.max(longest, started == null ? 0 : now - started);
    }
    batchNanos.add(longest);
  }

  /**
   * The time that 99% of the commits needed at most, each from the start of its first fetch to the
   * end of the transaction. Only after {@link #finish}.
   */
  long p99BatchMillis() {
    if (batchNanos.isEmpty()) {
      return 0;
    }
    List<Long> sorted = batchNanos.stream().sorted().toList();
    int rank = (int) Math.ceil(0.99 * sorted.size());
    return TimeUnit.NANOSECONDS.toMillis(sorted.get(rank - 1));
  }

  /** Commits the best alerts that reach the floor. */
  void commit(
      long oldDoneUpto,
      long newDoneUpto,
      long processed,
      List<AlertCandidate> alerts,
      List<Rejected> rejected,
      List<byte @Nullable []> tileRoots) {
    List<AlertCandidate> reached = alerts.stream().filter(stored).toList();
    leases.commit(
        unit,
        oldDoneUpto,
        newDoneUpto,
        processed,
        List.copyOf(onePerDomain(reached)),
        rejected,
        tileRoots);
  }

  /** What one alert is kept of; the certificate for FirstCert, the day for the others. */
  private record Key(short detector, @Nullable Object of, int brandId, String registrable) {
    static Key of(AlertCandidate a) {
      @Nullable Object of = a.isPerCertificate() ? ByteBuffer.wrap(a.leafHash()) : a.ctDay();
      return new Key(a.detector(), of, a.brandId(), a.registrable());
    }
  }

  /**
   * For FirstCert one alert per certificate, brand and registrable domain, which can match in
   * several names and ways. For the other detectors one per domain and day. Keeps the highest
   * score, then EXACT over TYPO over APPROX, then the smallest distance, the lowest label index,
   * the lowest start and the first name in alphabetical order. Alerts without a brand count as one
   * brand.
   */
  public static Collection<AlertCandidate> onePerDomain(List<AlertCandidate> alerts) {
    Map<Key, AlertCandidate> kept = new LinkedHashMap<>();
    alerts.stream().sorted(PREFERENCE).forEach(a -> kept.putIfAbsent(Key.of(a), a));
    return kept.values();
  }
}
