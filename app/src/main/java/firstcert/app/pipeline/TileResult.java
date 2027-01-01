package firstcert.app.pipeline;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What one tile gave.
 *
 * @param entries entries whose names were matched, without the rejected ones
 * @param rejectedNames names that cannot be matched, in entries that are otherwise fine
 * @param root the Merkle root over the leaf hashes of the processed entries, or null if one of them
 *     has none because it could not be decoded
 */
@SuppressWarnings("ArrayRecordComponent") // never compared
public record TileResult(
    String log,
    long tileIndex,
    int entries,
    List<AlertCandidate> alerts,
    List<Rejected> rejected,
    int rejectedNames,
    byte @Nullable [] root) {
  // Not a compact one: NullAway does not see there that the array may be null.
  public TileResult(
      String log,
      long tileIndex,
      int entries,
      List<AlertCandidate> alerts,
      List<Rejected> rejected,
      int rejectedNames,
      byte @Nullable [] root) {
    this.log = log;
    this.tileIndex = tileIndex;
    this.entries = entries;
    this.alerts = List.copyOf(alerts);
    this.rejected = List.copyOf(rejected);
    this.rejectedNames = rejectedNames;
    this.root = root;
  }

  /** Number of malformed entries. */
  public int rejectedEntries() {
    return rejected.stream().mapToInt(Rejected::count).sum();
  }
}
