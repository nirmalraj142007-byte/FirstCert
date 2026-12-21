package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.ct.LeafDecoder.DecodedTile;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CtDecodeTest {

  @Test
  void indexPathEncoding() {
    assertEquals("000", TileClient.encodeIndex(0));
    assertEquals("005", TileClient.encodeIndex(5));
    assertEquals("999", TileClient.encodeIndex(999));
    assertEquals("x001/000", TileClient.encodeIndex(1000));
    assertEquals("x001/x234/067", TileClient.encodeIndex(1234067));
    assertEquals("x007/x600/365", TileClient.encodeIndex(7600365));
    assertEquals("x001/x000/x000/000", TileClient.encodeIndex(1_000_000_000L));
    assertThrows(IllegalArgumentException.class, () -> TileClient.encodeIndex(-1));
  }

  @Test
  void dataTilePaths() {
    assertEquals("tile/data/x001/x234/067", TileClient.dataTilePath(1234067, 256));
    assertEquals("tile/data/x001/x234/067.p/129", TileClient.dataTilePath(1234067, 129));
    assertEquals("tile/data/000.p/1", TileClient.dataTilePath(0, 1));
    assertThrows(IllegalArgumentException.class, () -> TileClient.dataTilePath(1, 0));
    assertThrows(IllegalArgumentException.class, () -> TileClient.dataTilePath(1, 257));
  }

  @Test
  void checkpointFixtureMatchesPartialTile() {
    Checkpoint cp = Checkpoint.parse(Fixtures.checkpoint());
    assertEquals("log.sycamore.ct.letsencrypt.org/2027h1", cp.origin());
    assertEquals(Fixtures.PARTIAL_TILE, cp.treeSize() / 256);
    assertEquals(Fixtures.PARTIAL_WIDTH, cp.treeSize() % 256);
    assertEquals(32, cp.rootHash().length);
    assertTrue(cp.signatures().stream().anyMatch(s -> s.name().equals(cp.origin())));
  }

  @Test
  void fixturesDecodeWithoutRejections() {
    int full = 0;
    Set<ByteBuffer> hashes = new HashSet<>();
    for (long t : Fixtures.FULL_TILES) {
      DecodedTile d = LeafDecoder.decode(Fixtures.dataTile(t, 256), t * 256);
      assertEquals(List.of(), d.rejected());
      assertEquals(256, d.entries().size());
      checkTile(d, t * 256, Fixtures.hashTile(t, 256), hashes);
      full += d.entries().size();
    }
    assertEquals(1280, full);

    long p = Fixtures.PARTIAL_TILE;
    int w = Fixtures.PARTIAL_WIDTH;
    DecodedTile partial = LeafDecoder.decode(Fixtures.dataTile(p, w), p * 256, w);
    assertEquals(List.of(), partial.rejected());
    assertEquals(w, partial.entries().size());
    checkTile(partial, p * 256, Fixtures.hashTile(p, w), hashes);
    assertEquals(1280 + w, hashes.size(), "leaf hashes are unique");
  }

  /** Indices are consecutive and every leaf hash equals the log's level-0 tile hash. */
  private static void checkTile(DecodedTile d, long first, byte[] level0, Set<ByteBuffer> seen) {
    assertEquals(d.entries().size() * 32, level0.length);
    for (int i = 0; i < d.entries().size(); i++) {
      LogEntry e = d.entries().get(i);
      assertEquals(first + i, e.index());
      assertEquals(32, e.leafHash().length);
      assertArrayEquals(Arrays.copyOfRange(level0, i * 32, i * 32 + 32), e.leafHash());
      assertTrue(seen.add(ByteBuffer.wrap(e.leafHash())));
      assertEquals(e.type() == EntryType.PRECERT_ENTRY ? 32 : 0, e.issuerKeyHash().length);
      assertTrue(e.timestampMillis() > 1_700_000_000_000L);
    }
  }

  @Test
  void dedupeKeysForEveryFixtureEntry() {
    long t = Fixtures.FULL_TILES.get(0);
    DecodedTile d = LeafDecoder.decode(Fixtures.dataTile(t, 256), t * 256);
    Set<ByteBuffer> keys = new HashSet<>();
    for (LogEntry e : d.entries()) {
      byte[] k = Dedupe.dedupeKey(e);
      assertEquals(32, k.length);
      keys.add(ByteBuffer.wrap(k));
    }
    // A tile can hold a precert and its final certificate; they share a key.
    assertTrue(keys.size() <= d.entries().size() && keys.size() > 128);
  }

  @Test
  void dedupeRejectsGarbageCertificate() {
    LogEntry bad =
        new LogEntry(
            1,
            0,
            EntryType.X509_ENTRY,
            new byte[] {0x30, 0x03, 1, 2},
            new byte[0],
            List.of(),
            new byte[32]);
    MalformedEntryException e =
        assertThrows(MalformedEntryException.class, () -> Dedupe.dedupeKey(bad));
    assertEquals(MalformedEntryException.Reason.BAD_CERTIFICATE, e.reason());
  }

  @Test
  void oversizedEntryWithIntactFramingIsRejectedAlone() {
    byte[] big = x509Entry(LeafDecoder.MAX_ENTRY_BYTES);
    byte[] small = x509Entry(100);
    byte[] tile = new byte[big.length + small.length];
    System.arraycopy(big, 0, tile, 0, big.length);
    System.arraycopy(small, 0, tile, big.length, small.length);
    DecodedTile d = LeafDecoder.decode(tile, 10, 2);
    assertEquals(1, d.entries().size());
    assertEquals(11, d.entries().get(0).index());
    assertEquals(
        List.of(new LeafDecoder.Rejected(MalformedEntryException.Reason.OVERSIZED, 0, 10, 1)),
        d.rejected());
  }

  @Test
  void framingErrorRejectsRestOfTile() {
    byte[] ok = x509Entry(100);
    byte[] tile = Arrays.copyOf(ok, ok.length + 20);
    tile[ok.length + 9] = 7; // entry_type 7 in the second entry
    DecodedTile d = LeafDecoder.decode(tile, 0, 256);
    assertEquals(1, d.entries().size());
    assertEquals(
        List.of(
            new LeafDecoder.Rejected(
                MalformedEntryException.Reason.BAD_ENTRY_TYPE, ok.length, 1, 255)),
        d.rejected());
  }

  /** An x509 TileLeaf with a certLen-byte dummy certificate, no extensions, empty chain. */
  private static byte[] x509Entry(int certLen) {
    ByteBuffer b = ByteBuffer.allocate(8 + 2 + 3 + certLen + 2 + 2);
    b.putLong(1_750_000_000_000L).putShort((short) 0);
    b.put((byte) (certLen >>> 16)).put((byte) (certLen >>> 8)).put((byte) certLen);
    b.put(new byte[certLen]).putShort((short) 0).putShort((short) 0);
    return b.array();
  }
}
