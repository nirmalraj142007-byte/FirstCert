package firstcert.app.pipeline;

import java.util.List;

/**
 * What one tile gave.
 *
 * @param entries entries whose names were matched, without the rejected ones
 * @param rejectedNames names that cannot be matched, in entries that are otherwise fine
 */
public record TileResult(
    String log,
    long tileIndex,
    int entries,
    List<AlertCandidate> alerts,
    List<Rejected> rejected,
    int rejectedNames) {
  public TileResult {
    alerts = List.copyOf(alerts);
    rejected = List.copyOf(rejected);
  }

  /** Number of malformed entries. */
  public int rejectedEntries() {
    return rejected.stream().mapToInt(Rejected::count).sum();
  }
}
