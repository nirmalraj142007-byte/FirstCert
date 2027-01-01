package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.ct.MerkleVerifier.Result;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

/** The saved tiles against the real signed root, and small trees made by the definition. */
class MerkleVerifierTest {
  private static final VerifiedCheckpoint CHECKPOINT = Fixtures.FILES.checkpoint(Fixtures.INFO);

  private static MerkleVerifier verifier(LogFiles files) {
    return new MerkleVerifier(CHECKPOINT, files, Fixtures.INFO);
  }

  /** The leaf hashes that the decoder computes from the certificates. */
  private static List<byte[]> leaves(long tile) {
    return LeafDecoder.decode(Fixtures.dataTile(tile, 256), tile * 256).entries().stream()
        .map(LogEntry::leafHash)
        .toList();
  }

  private static byte[] root(List<byte[]> leaves) {
    byte[] all = new byte[leaves.size() * 32];
    for (int i = 0; i < leaves.size(); i++) {
      System.arraycopy(leaves.get(i), 0, all, i * 32, 32);
    }
    return MerkleTree.tileRoot(all);
  }

  @Example
  void theDecodedTilesAreInTheSignedTree() {
    MerkleVerifier v = verifier(Fixtures.FILES);
    for (long tile : Fixtures.FULL_TILES) {
      assertEquals(new Result(true, ""), v.verify(tile, root(leaves(tile))));
      assertEquals(new Result(true, ""), v.verifyLeaves(tile, leaves(tile)));
    }
  }

  @Example
  void swappedLeavesAndOtherTilesFail() {
    MerkleVerifier v = verifier(Fixtures.FILES);
    long tile = Fixtures.FULL_TILES.getFirst();
    List<byte[]> swapped = new ArrayList<>(leaves(tile));
    Collections.swap(swapped, 10, 11);
    assertFalse(v.verify(tile, root(swapped)).ok());
    Result r = v.verifyLeaves(tile, swapped);
    assertEquals("entry " + (tile * 256 + 10) + " has another leaf hash in the log", r.reason());
    assertFalse(v.verifyLeaves(tile, swapped.subList(0, 255)).ok());
    assertFalse(v.verify(tile + 1, root(leaves(tile))).ok());
    assertFalse(v.verify(Fixtures.PARTIAL_TILE, root(leaves(tile))).ok());
    assertFalse(v.verify(-1, root(leaves(tile))).ok());
  }

  /** Whoever serves the hash tiles cannot make a wrong tile look right. */
  @Example
  void aChangedHashTileProvesNothing() {
    long tile = Fixtures.FULL_TILES.getFirst();
    byte[] root = root(leaves(tile));
    for (String changed :
        List.of(
            "tile/0/x007/x600/370.p/129",
            "tile/1/x029/688.p/242",
            "tile/2/115.p/248",
            "tile/3/000.p/115")) {
      LogFiles files =
          (log, path) -> {
            byte[] hashes = Fixtures.bytes(path).clone();
            if (path.equals(changed)) {
              hashes[5] ^= 1;
            }
            return hashes;
          };
      Result r = verifier(files).verify(tile, root);
      assertEquals(new Result(false, "the log's hash tiles do not give the signed root"), r);
    }
    LogFiles short1 = (log, path) -> new byte[31];
    assertThrows(CtFetchException.class, () -> verifier(short1).verify(tile, root));
  }

  /**
   * A log with these leaf hashes: every tile by its definition, without partial ones if told so.
   */
  private static LogFiles log(List<byte[]> leaves, boolean partialTiles) {
    Map<String, byte[]> files = new HashMap<>();
    List<byte[]> hashes = leaves;
    for (int level = 0; !hashes.isEmpty(); level++) {
      List<byte[]> above = new ArrayList<>();
      for (int from = 0; from < hashes.size(); from += 256) {
        int width = Math.min(256, hashes.size() - from);
        List<byte[]> tile = hashes.subList(from, from + width);
        byte[] all = new byte[width * 32];
        for (int i = 0; i < width; i++) {
          System.arraycopy(tile.get(i), 0, all, i * 32, 32);
        }
        if (width == 256) {
          above.add(mth(tile));
        }
        if (width == 256 || partialTiles) {
          files.put(TileClient.hashTilePath(level, from / 256, width), all);
        } else {
          // The log has grown since, and the rest of the tile is there.
          byte[] grown = Arrays.copyOf(all, 256 * 32);
          Arrays.fill(grown, all.length, grown.length, (byte) 7);
          files.put(TileClient.hashTilePath(level, from / 256, 256), grown);
        }
      }
      hashes = above;
    }
    return (log, path) -> {
      byte[] file = files.get(path);
      if (file == null) {
        throw partialTiles
            ? new TileNotFoundException(path)
            : new CtFetchException(CtFetchException.Reason.UNEXPECTED_STATUS, "status 403");
      }
      return file;
    };
  }

  /** MTH of RFC 6962, 2.1, word for word; the leaves are hashed already. */
  private static byte[] mth(List<byte[]> d) {
    if (d.size() == 1) {
      return d.getFirst();
    }
    int k = Integer.highestOneBit(d.size() - 1);
    return MerkleTree.node(mth(d.subList(0, k)), mth(d.subList(k, d.size())));
  }

  private static List<byte[]> hashes(int count) {
    List<byte[]> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      out.add(MerkleTree.sha256().digest(("leaf " + i).getBytes(StandardCharsets.UTF_8)));
    }
    return out;
  }

  private static MerkleVerifier verifier(List<byte[]> leaves, LogFiles files) {
    Checkpoint c = new Checkpoint("o", leaves.size(), mth(leaves), List.of(), "");
    return new MerkleVerifier(new VerifiedCheckpoint(c, Instant.EPOCH), files, Fixtures.INFO);
  }

  @Property(tries = 60)
  void treesOfAnySize(
      @ForAll @IntRange(min = 256, max = 5_000) int size, @ForAll boolean partialTiles) {
    List<byte[]> leaves = hashes(size);
    MerkleVerifier v = verifier(leaves, log(leaves, partialTiles));
    for (int tile = 0; tile < size / 256; tile++) {
      List<byte[]> own = leaves.subList(tile * 256, tile * 256 + 256);
      assertArrayEquals(mth(own), root(own));
      assertTrue(v.verify(tile, root(own)).ok());
      assertEquals(tile == 1, v.verify(1, root(own)).ok());
    }
    assertFalse(v.verify(size / 256, root(leaves.subList(0, 256))).ok());
  }

  /** Full tiles of level 1 need one of level 2, and a tree of exactly 65,536 has no edge below. */
  @Example
  void treesWithThreeLevels() {
    for (int size : new int[] {65_536, 70_000}) {
      List<byte[]> leaves = hashes(size);
      LogFiles files = log(leaves, true);
      byte[] third = root(leaves.subList(2 * 256, 3 * 256));
      assertTrue(verifier(leaves, files).verify(2, third).ok());
      LogFiles changed =
          (log, path) -> {
            byte[] hashes = files.read(log, path).clone();
            if (path.equals("tile/1/000")) {
              hashes[2 * 32] ^= 1;
            }
            return hashes;
          };
      assertEquals(
          "hash tile 0 of level 1 does not belong to the signed root",
          verifier(leaves, changed).verify(2, third).reason());
    }
  }
}
