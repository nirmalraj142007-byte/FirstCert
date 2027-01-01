package firstcert.ct;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** The hashes of RFC 6962, section 2.1, for complete subtrees. */
public final class MerkleTree {
  public static final int HASH_BYTES = 32;

  private static final byte NODE = 0x01;

  private MerkleTree() {}

  /**
   * The root over the hashes of one full tile.
   *
   * @param hashes 256 hashes, one after the other
   */
  public static byte[] tileRoot(byte[] hashes) {
    if (hashes.length != TileClient.FULL_WIDTH * HASH_BYTES) {
      throw new IllegalArgumentException("not a full tile: " + hashes.length + " bytes");
    }
    return root(hashes, 0, TileClient.FULL_WIDTH);
  }

  /** The root over {@code count} hashes from hash {@code first} on; count is a power of two. */
  static byte[] root(byte[] hashes, int first, int count) {
    MessageDigest sha = sha256();
    byte[] level = Arrays.copyOfRange(hashes, first * HASH_BYTES, (first + count) * HASH_BYTES);
    for (int n = count; n > 1; n /= 2) {
      for (int i = 0; i < n / 2; i++) {
        sha.update(NODE);
        sha.update(level, 2 * i * HASH_BYTES, 2 * HASH_BYTES);
        System.arraycopy(sha.digest(), 0, level, i * HASH_BYTES, HASH_BYTES);
      }
    }
    return Arrays.copyOf(level, HASH_BYTES);
  }

  static byte[] node(byte[] left, byte[] right) {
    MessageDigest sha = sha256();
    sha.update(NODE);
    sha.update(left);
    return sha.digest(right);
  }

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 missing from the JDK", e);
    }
  }
}
