package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.match.IndexCorruptException.Reason;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IndexFileTest {
  private final Path dir;

  IndexFileTest(@TempDir Path dir) {
    this.dir = dir;
  }

  private final BrandIndex small =
      TestWatchlists.index(List.of("paypal", "amazon", "google-pay"), "paypal.com", "a.net");

  @Test
  void roundTripOfTheCommittedWatchlist() {
    BrandIndex before = BrandIndex.build(TestWatchlists.v0(), TestWatchlists.v0List());
    Path file = dir.resolve("v0.fcix");
    IndexFile.write(before, file);
    BrandIndex after = IndexFile.read(file);
    assertSameIndex(before, after);
    // The key read back is the one the fingerprints were made with.
    assertTrue(after.isTrancoDomain("paypal.com"));
    assertFalse(after.isTrancoDomain("login-paypal-secure.com"));
    // Likewise the key of the delete-keys.
    NormalizedName typo =
        assertInstanceOf(Normalized.class, new Normalizer().normalize("paypa1.com")).name();
    assertTrue(after.match(typo).stream().anyMatch(m -> m.type() == MatchType.TYPO));
    assertEquals(before.match(typo), after.match(typo));
  }

  @Test
  void olderVersionsAreRejected() throws IOException {
    for (byte version : new byte[] {1, 2, 3}) {
      byte[] old = smallFile();
      old[7] = version;
      assertEquals(Reason.BAD_VERSION, reasonFor(old), "version " + version);
    }
  }

  @Test
  void roundTripOfAnEmptyWatchlist() {
    BrandIndex before = TestWatchlists.index(List.of());
    Path file = dir.resolve("empty.fcix");
    IndexFile.write(before, file);
    assertSameIndex(before, IndexFile.read(file));
  }

  @Test
  void headerIsAsDocumentedAndNoTemporaryFileStays() throws IOException {
    Path file = dir.resolve("sub/small.fcix");
    IndexFile.write(small, file);
    IndexFile.write(small, file); // replaces
    byte[] bytes = Files.readAllBytes(file);
    assertArrayEquals(new byte[] {'F', 'C', 'I', 'X', 0, 0, 0, 4}, Arrays.copyOf(bytes, 8));
    assertArrayEquals(small.watchlist().sha256(), Arrays.copyOfRange(bytes, 8, 40));
    try (Stream<Path> files = Files.list(file.resolveSibling(""))) {
      assertEquals(List.of(file), files.toList());
    }
  }

  @Test
  void anyFlippedByteIsDetected() throws IOException {
    byte[] good = smallFile();
    for (int i = 0; i < good.length; i++) {
      for (int flip : new int[] {0x01, 0xFF}) {
        byte[] bad = good.clone();
        bad[i] ^= (byte) flip;
        Reason expected = i < 4 ? Reason.BAD_MAGIC : i < 8 ? Reason.BAD_VERSION : Reason.BAD_CRC;
        assertEquals(expected, reasonFor(bad), "byte " + i);
      }
    }
  }

  @Test
  void anyTruncationIsDetected() throws IOException {
    byte[] good = smallFile();
    for (int length = 0; length < good.length; length++) {
      assertEquals(Reason.TRUNCATED, reasonFor(Arrays.copyOf(good, length)), "length " + length);
    }
  }

  private byte[] smallFile() throws IOException {
    Path file = dir.resolve("small.fcix");
    IndexFile.write(small, file);
    return Files.readAllBytes(file);
  }

  private Reason reasonFor(byte[] content) throws IOException {
    Path file = dir.resolve("bad.fcix");
    Files.write(file, content);
    return assertThrows(IndexCorruptException.class, () -> IndexFile.read(file)).reason();
  }

  private static void assertSameIndex(BrandIndex a, BrandIndex b) {
    ContainmentIndex x = a.containment();
    ContainmentIndex y = b.containment();
    assertArrayEquals(x.brandBytes, y.brandBytes);
    assertArrayEquals(x.brandOffset, y.brandOffset);
    assertArrayEquals(x.brandLength, y.brandLength);
    assertArrayEquals(x.distinctLengths, y.distinctLengths);
    assertArrayEquals(x.table, y.table);
    assertEquals(x.base(), y.base());
    assertEquals(a.tranco().k0, b.tranco().k0);
    assertEquals(a.tranco().k1, b.tranco().k1);
    assertArrayEquals(a.tranco().fingerprints, b.tranco().fingerprints);
    assertArrayEquals(a.deleteKeys().table, b.deleteKeys().table);
    assertArrayEquals(a.deleteKeys().postingStart, b.deleteKeys().postingStart);
    assertArrayEquals(a.deleteKeys().postings, b.deleteKeys().postings);
    assertEquals(a.deleteKeys().k0, b.deleteKeys().k0);
    assertEquals(a.deleteKeys().k1, b.deleteKeys().k1);
    assertEquals(a.stats(), b.stats());
    Watchlist v = a.watchlist();
    Watchlist w = b.watchlist();
    assertEquals(v.brands(), w.brands());
    assertEquals(v.trancoListId(), w.trancoListId());
    assertEquals(v.trancoFileSha256(), w.trancoFileSha256());
    assertArrayEquals(v.sha256(), w.sha256());
  }
}
