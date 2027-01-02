package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LeafDecoder.Rejected;
import firstcert.ct.MalformedEntryException.Reason;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// JUnit's @Tag covers the @Test; jqwik reads only its own @Tag for the properties.
@Tag("fuzz")
@net.jqwik.api.Tag("fuzz")
class DecoderFuzzTest {
  private static final List<byte[]> TILES = new ArrayList<>();
  private static final List<int[]> ENTRY_STARTS = new ArrayList<>();

  static {
    for (long t : Fixtures.FULL_TILES) {
      TILES.add(Fixtures.dataTile(t, 256));
    }
    TILES.add(Fixtures.dataTile(Fixtures.PARTIAL_TILE, Fixtures.PARTIAL_WIDTH));
    for (byte[] tile : TILES) {
      ENTRY_STARTS.add(entryStarts(tile));
    }
  }

  @Property
  void arbitraryBytes(@ForAll @Size(max = 70_000) byte[] tile) {
    decodeSafely(tile);
  }

  /** One mutated fixture tile: some bytes XORed, then optionally truncated. */
  record Mutation(int tile, List<int[]> flips, int cut) {}

  @Provide
  Arbitrary<Mutation> mutations() {
    return Arbitraries.integers()
        .between(0, TILES.size() - 1)
        .flatMap(t -> {
          int len = TILES.get(t).length;
          int[] starts = ENTRY_STARTS.get(t);
          Arbitrary<Integer> anywhere = Arbitraries.integers().between(0, len - 1);
          // Bias half the flips into entry headers, where the length fields live.
          Arbitrary<Integer> header =
              Combinators.combine(
                      Arbitraries.integers().between(0, starts.length - 1),
                      Arbitraries.integers().between(0, 15))
                  .as((i, d) -> Math.min(len - 1, starts[i] + d));
          Arbitrary<int[]> flip =
              Combinators.combine(
                      Arbitraries.oneOf(anywhere, header), Arbitraries.integers().between(1, 255))
                  .as((pos, x) -> new int[] {pos, x});
          Arbitrary<Integer> cut =
              Arbitraries.frequencyOf(
                  Tuple.of(1, Arbitraries.integers().between(0, len)),
                  Tuple.of(1, Arbitraries.just(len)));
          return Combinators.combine(flip.list().ofMaxSize(8), cut)
              .as((f, c) -> new Mutation(t, f, c));
        });
  }

  @Property
  void mutatedFixtureTiles(@ForAll("mutations") Mutation m) {
    byte[] tile = Arrays.copyOf(TILES.get(m.tile()), m.cut());
    for (int[] f : m.flips()) {
      if (f[0] < tile.length) {
        tile[f[0]] ^= (byte) f[1];
      }
    }
    decodeSafely(tile);
  }

  @Test
  void replaySeeds() throws IOException {
    Map<String, Reason> expected =
        Map.of(
            "truncated-entry.bin", Reason.TRUNCATED,
            "oversized-length-prefix.bin", Reason.OVERSIZED,
            "entry-type-7.bin", Reason.BAD_ENTRY_TYPE,
            // Four entries each, from "fixtures corrupt".
            "truncated-last-entry.bin", Reason.TRUNCATED,
            "length-over-64-kib.bin", Reason.OVERSIZED,
            "broken-der.bin", Reason.BAD_DER);
    List<Path> seeds;
    try (Stream<Path> s = Files.list(Path.of("src/test/resources/fuzz-seeds/leaf"))) {
      seeds = s.sorted().toList();
    }
    assertEquals(expected.size(), seeds.size(), "every seed has an expected reason");
    for (Path seed : seeds) {
      DecodedTile d = decodeSafely(Files.readAllBytes(seed));
      assertEquals(
          expected.get(seed.getFileName().toString()), firstReason(d).orElseThrow(), seed + "");
    }
  }

  /** Why the decoder, or else the reader of the certificates, rejects something of the tile. */
  private static Optional<Reason> firstReason(DecodedTile d) {
    if (!d.rejected().isEmpty()) {
      return Optional.of(d.rejected().get(0).reason());
    }
    for (LogEntry e : d.entries()) {
      try {
        CertNames.extract(e);
      } catch (MalformedEntryException ex) {
        return Optional.of(ex.reason());
      }
    }
    return Optional.empty();
  }

  /** Decoding returns or throws only MalformedEntryException; results are self-consistent. */
  private static DecodedTile decodeSafely(byte[] tile) {
    DecodedTile d;
    try {
      d = LeafDecoder.decode(tile, 1000);
    } catch (MalformedEntryException allowed) {
      return new DecodedTile(List.of(), List.of(), 0);
    }
    for (LogEntry e : d.entries()) {
      assertEquals(32, e.leafHash().length);
      assertTrue(e.certOrTbsDer().length > 0);
    }
    for (Rejected r : d.rejected()) {
      assertTrue(r.count() >= 1 && r.offset() >= 0 && r.offset() <= tile.length);
    }
    try {
      DecodedTile whole = LeafDecoder.decodeTile(tile, "log", 0, 256);
      int rejected = whole.rejected().stream().mapToInt(Rejected::count).sum();
      assertEquals(256, whole.entries().size() + rejected);
    } catch (TileEntryCountException e) {
      assertTrue(e.actual() != 256);
    }
    return d;
  }

  /** The offset of every entry of a well-formed tile. */
  static int[] entryStarts(byte[] tile) {
    List<Integer> starts = new ArrayList<>();
    int pos = 0;
    DecodedTile d = LeafDecoder.decode(tile, 0);
    // Recover offsets by re-walking the framing of the decoded entries.
    for (LogEntry e : d.entries()) {
      starts.add(pos);
      int len =
          8 + 2 + (e.type() == EntryType.PRECERT_ENTRY ? 32 : 0) + 3 + e.certOrTbsDer().length;
      int ext = ((tile[pos + len] & 0xFF) << 8) | (tile[pos + len + 1] & 0xFF);
      len += 2 + ext;
      if (e.type() == EntryType.PRECERT_ENTRY) {
        int pre =
            ((tile[pos + len] & 0xFF) << 16)
                | ((tile[pos + len + 1] & 0xFF) << 8)
                | (tile[pos + len + 2] & 0xFF);
        len += 3 + pre;
      }
      len += 2 + 32 * e.chainFingerprints().size();
      pos += len;
    }
    assertEquals(tile.length, pos);
    return starts.stream().mapToInt(Integer::intValue).toArray();
  }
}
