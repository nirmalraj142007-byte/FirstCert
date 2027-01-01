package firstcert.ct;

import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LogList.LogInfo;
import java.util.Arrays;

/** Reads the hash tiles of one log. What they say is not trusted: see {@link MerkleVerifier}. */
final class HashTiles {
  private final LogFiles files;
  private final LogInfo log;

  HashTiles(LogFiles files, LogInfo log) {
    this.files = files;
    this.log = log;
  }

  /**
   * The first {@code width} hashes of a tile. A log may delete a partial tile once there is the
   * full one, which begins with the same hashes.
   */
  byte[] read(int level, long index, int width) {
    String path = TileClient.hashTilePath(level, index, width);
    if (width == TileClient.FULL_WIDTH) {
      return sized(path, files.read(log, path), width);
    }
    byte[] partial;
    try {
      partial = files.read(log, path);
    } catch (CtFetchException e) {
      // Some logs answer 403 instead of 404 for a file that does not exist.
      if (e.reason() != Reason.NOT_FOUND && e.reason() != Reason.UNEXPECTED_STATUS) {
        throw e;
      }
      try {
        byte[] full = read(level, index, TileClient.FULL_WIDTH);
        return Arrays.copyOf(full, width * MerkleTree.HASH_BYTES);
      } catch (CtFetchException noFullTile) {
        e.addSuppressed(noFullTile);
        throw e;
      }
    }
    return sized(path, partial, width);
  }

  private byte[] sized(String path, byte[] hashes, int width) {
    if (hashes.length != width * MerkleTree.HASH_BYTES) {
      throw new CtFetchException(
          Reason.BAD_BODY, path + " of " + log.name() + " has " + hashes.length + " bytes");
    }
    return hashes;
  }
}
