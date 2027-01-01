package firstcert.ct;

import firstcert.ct.LogList.LogInfo;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Proves that full data tiles are in the tree whose root a log has signed (c2sp.org/tlog-tiles).
 *
 * <p>The root of data tile n is hash n of level 1. The hashes that no full tile holds yet, in the
 * partial tiles at the right edge of every level, give the root of the whole tree: only if that is
 * the signed one are they believed. A full hash tile is believed if its own root is a hash of a
 * believed tile one level above. So a wrong hash anywhere ends in a failure, never in a proof.
 *
 * <p>Keeps the hash tiles that it has proven. Not thread-safe.
 */
public final class MerkleVerifier {
  private static final int TILE_BITS = 8;

  /** Enough for every tree size that fits into 63 bits. */
  private static final int LEVELS = 8;

  private final VerifiedCheckpoint checkpoint;
  private final HashTiles tiles;

  private record TileId(int level, long index) {}

  private final Map<TileId, byte[]> proven = new HashMap<>();

  /** The partial tiles by level, once they have given the signed root. */
  private @Nullable Map<Integer, byte[]> edge;

  public MerkleVerifier(VerifiedCheckpoint checkpoint, LogFiles files, LogInfo log) {
    this.checkpoint = checkpoint;
    this.tiles = new HashTiles(files, log);
  }

  /**
   * Whether something is proven.
   *
   * @param reason why not; empty if it is
   */
  public record Result(boolean ok, String reason) {
    private static final Result PROVEN = new Result(true, "");

    private static Result failed(String reason) {
      return new Result(false, reason);
    }
  }

  /** A hash tile that does not lead to the signed root. */
  private static final class UnprovenException extends Exception {
    private static final long serialVersionUID = 1L;

    UnprovenException(String message) {
      super(message);
    }
  }

  /**
   * Whether the entries with this root are the ones of a data tile in the signed tree.
   *
   * @param tile the number of a full data tile
   * @param root over the leaf hashes of its entries ({@link MerkleTree#tileRoot})
   * @throws CtFetchException if a hash tile cannot be read, so that nothing can be said
   */
  public Result verify(long tile, byte[] root) {
    if (tile < 0 || tile >= hashesAt(1)) {
      return Result.failed(
          "tile " + tile + " is not within the checkpoint of size " + checkpoint.treeSize());
    }
    try {
      return Arrays.equals(hash(1, tile), root)
          ? Result.PROVEN
          : Result.failed("tile " + tile + " has another root in the log");
    } catch (UnprovenException e) {
      return Result.failed(e.getMessage() == null ? "" : e.getMessage());
    }
  }

  /**
   * {@link #verify(long, byte[])} for the leaf hashes themselves. They are compared with the log's
   * own first, which tells which entry differs.
   */
  public Result verifyLeaves(long tile, List<byte[]> leafHashes) {
    int width = TileClient.FULL_WIDTH;
    if (leafHashes.size() != width) {
      return Result.failed("tile " + tile + " has " + leafHashes.size() + " leaf hashes");
    }
    if (tile < 0 || tile >= hashesAt(1)) {
      return verify(tile, new byte[0]);
    }
    byte[] ofLog = tiles.read(0, tile, width);
    for (int i = 0; i < width; i++) {
      int at = i * MerkleTree.HASH_BYTES;
      if (!Arrays.equals(Arrays.copyOfRange(ofLog, at, at + 32), leafHashes.get(i))) {
        return Result.failed("entry " + (tile * width + i) + " has another leaf hash in the log");
      }
    }
    return verify(tile, MerkleTree.tileRoot(ofLog));
  }

  /** How many hashes a level has: one for every 256^level entries. */
  private long hashesAt(int level) {
    return checkpoint.treeSize() >>> (TILE_BITS * level);
  }

  /** A proven hash of a level. */
  private byte[] hash(int level, long n) throws UnprovenException {
    byte[] tile = tile(level, n / TileClient.FULL_WIDTH);
    int at = (int) (n % TileClient.FULL_WIDTH) * MerkleTree.HASH_BYTES;
    return Arrays.copyOfRange(tile, at, at + MerkleTree.HASH_BYTES);
  }

  /** A proven tile. Every level is 256 times smaller, so the last one is a partial tile. */
  private byte[] tile(int level, long index) throws UnprovenException {
    Map<Integer, byte[]> partial = edge();
    if (index == hashesAt(level) / TileClient.FULL_WIDTH) {
      byte[] hashes = partial.get(level);
      if (hashes == null) {
        throw new IllegalStateException("no hash in tile " + index + " of level " + level);
      }
      return hashes;
    }
    TileId id = new TileId(level, index);
    byte[] known = proven.get(id);
    if (known != null) {
      return known;
    }
    byte[] hashes = tiles.read(level, index, TileClient.FULL_WIDTH);
    if (!Arrays.equals(hash(level + 1, index), MerkleTree.tileRoot(hashes))) {
      throw new UnprovenException(
          "hash tile " + index + " of level " + level + " does not belong to the signed root");
    }
    proven.put(id, hashes);
    return hashes;
  }

  /** The partial tiles, if they give the signed root. */
  private Map<Integer, byte[]> edge() throws UnprovenException {
    Map<Integer, byte[]> known = edge;
    if (known != null) {
      return known;
    }
    Map<Integer, byte[]> partial = new HashMap<>();
    byte[] root = null;
    // The tree splits into complete subtrees, one for each bit of its size, the smallest at the
    // right end. Its root joins them from right to left.
    for (int level = 0; level < LEVELS; level++) {
      int width = (int) (hashesAt(level) % TileClient.FULL_WIDTH);
      if (width == 0) {
        continue;
      }
      byte[] hashes = tiles.read(level, hashesAt(level) / TileClient.FULL_WIDTH, width);
      partial.put(level, hashes);
      int end = width;
      for (int count = 1; count <= end; count *= 2) {
        if ((width & count) != 0) {
          end -= count;
          byte[] subtree = MerkleTree.root(hashes, end, count);
          root = root == null ? subtree : MerkleTree.node(subtree, root);
        }
      }
    }
    if (!Arrays.equals(root, checkpoint.rootHash())) {
      throw new UnprovenException("the log's hash tiles do not give the signed root");
    }
    edge = partial;
    return partial;
  }
}
