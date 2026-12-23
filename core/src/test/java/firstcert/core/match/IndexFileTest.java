package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.core.match.IndexCorruptException.Reason;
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
      BrandIndex.build(
          TestWatchlists.of(List.of("paypal", "amazon", "google-pay"), "paypal.com", "a.net"));

  @Test
  void roundTripOfTheCommittedWatchlist() {
    BrandIndex before = BrandIndex.build(Watchlist.load(TestWatchlists.V0));
    Path file = dir.resolve("v0.fcix");
    IndexFile.write(before, file);
    assertSameIndex(before, IndexFile.read(file));
  }

  @Test
  void roundTripOfAnEmptyWatchlist() {
    BrandIndex before = BrandIndex.build(TestWatchlists.of(List.of()));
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
    assertArrayEquals(new byte[] {'F', 'C', 'I', 'X', 0, 0, 0, 1}, Arrays.copyOf(bytes, 8));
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
    Watchlist v = a.watchlist();
    Watchlist w = b.watchlist();
    assertEquals(v.brands(), w.brands());
    assertEquals(v.trancoListId(), w.trancoListId());
    assertEquals(v.trancoFileSha256(), w.trancoFileSha256());
    assertArrayEquals(v.trancoRegistrableFingerprints(), w.trancoRegistrableFingerprints());
    assertArrayEquals(v.sha256(), w.sha256());
  }
}
