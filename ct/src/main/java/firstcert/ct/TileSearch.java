package firstcert.ct;

import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LogList.LogInfo;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds entries of a log by time: a binary search over the full data tiles by the timestamp of
 * their first entry, then a look into one tile. Logs add entries roughly in the order of their
 * timestamps but need not keep it exactly, so near the result single entries can be on the wrong
 * side. Not thread-safe.
 */
public final class TileSearch {
  private final TileSource source;
  private final LogInfo log;
  private final long fullTiles;
  private final Map<Long, List<LogEntry>> fetched = new HashMap<>();

  /**
   * A search in one log.
   *
   * @param treeSize from a checkpoint of the log; entries after its last full tile are not searched
   */
  public TileSearch(TileSource source, LogInfo log, long treeSize) {
    this.source = source;
    this.log = log;
    this.fullTiles = treeSize / TileClient.FULL_WIDTH;
  }

  /**
   * Index of the first entry with a timestamp of {@code t} or later.
   *
   * @throws IllegalArgumentException if the full tiles do not reach {@code t} yet
   */
  public long firstAtOrAfter(Instant t) {
    long millis = t.toEpochMilli();
    long low = 0; // tiles below low begin before t
    long high = fullTiles; // tiles from high on begin at t or later
    while (low < high) {
      long middle = (low + high) >>> 1;
      if (tile(middle).getFirst().timestampMillis() < millis) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }
    // t may be reached inside the last tile that begins before it.
    if (low > 0) {
      for (LogEntry e : tile(low - 1)) {
        if (e.timestampMillis() >= millis) {
          return e.index();
        }
      }
    }
    if (low == fullTiles) {
      throw new IllegalArgumentException(
          "the full tiles of " + log.name() + " end before " + t + ", at tile " + fullTiles);
    }
    return low * TileClient.FULL_WIDTH;
  }

  /** The decoded entries of a tile, at least one. */
  private List<LogEntry> tile(long index) {
    return fetched.computeIfAbsent(
        index,
        i -> {
          List<LogEntry> entries = source.fetch(log, i, TileClient.FULL_WIDTH).entries();
          if (entries.isEmpty()) {
            throw new CtFetchException(
                Reason.BAD_BODY, "no readable entry in tile " + i + " of " + log.name());
          }
          return entries;
        });
  }
}
