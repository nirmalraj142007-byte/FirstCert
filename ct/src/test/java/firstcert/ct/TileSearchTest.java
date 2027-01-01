package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;
import org.junit.jupiter.api.Test;

class TileSearchTest {
  static final LogInfo LOG =
      new LogInfo(
          "op",
          "Test log",
          new byte[0],
          new byte[0],
          "localhost",
          URI.create("http://localhost/"),
          Instant.MIN,
          Instant.MAX,
          "usable");

  /** A log whose entry {@code i} has the timestamp {@code i / perMillis}. */
  private static TileSource log(long perMillis) {
    return (log, tile, width) -> {
      List<LogEntry> entries = new ArrayList<>();
      for (long i = tile * 256; i < tile * 256 + width; i++) {
        entries.add(entry(i, i / perMillis));
      }
      return new DecodedTile(entries, List.of(), 0);
    };
  }

  static LogEntry entry(long index, long millis) {
    return new LogEntry(
        index, millis, EntryType.X509_ENTRY, new byte[0], new byte[0], List.of(), new byte[32]);
  }

  @Property
  void findsTheFirstEntryAtOrAfterATime(
      @ForAll @LongRange(min = 1, max = 2_000) long perMillis,
      @ForAll @IntRange(min = 1, max = 5_000) int tiles,
      @ForAll @LongRange(min = 0, max = 1_000_000) long seed) {
    long lastMillis = (tiles * 256L - 1) / perMillis;
    long t = seed % (lastMillis + 1);
    TileSearch search = new TileSearch(log(perMillis), LOG, tiles * 256L + 17);
    assertEquals(t * perMillis, search.firstAtOrAfter(Instant.ofEpochMilli(t)));
  }

  @Test
  void aTimeAfterTheLastFullTileIsRefused() {
    TileSearch search = new TileSearch(log(1), LOG, 512);
    assertEquals(511, search.firstAtOrAfter(Instant.ofEpochMilli(511)));
    assertThrows(
        IllegalArgumentException.class, () -> search.firstAtOrAfter(Instant.ofEpochMilli(512)));
    TileSearch empty = new TileSearch(log(1), LOG, 255);
    assertThrows(IllegalArgumentException.class, () -> empty.firstAtOrAfter(Instant.EPOCH));
  }
}
