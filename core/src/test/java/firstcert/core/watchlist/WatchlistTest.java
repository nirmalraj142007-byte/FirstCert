package firstcert.core.watchlist;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.hash.Hashing;
import firstcert.core.watchlist.WatchlistException.Reason;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WatchlistTest {
  private static final Path DATA = Path.of("../data");
  private static final Path V0 = DATA.resolve("watchlist/watchlist-v0.json");

  private final Path dir;

  WatchlistTest(@TempDir Path dir) {
    this.dir = dir;
  }

  @Test
  void picksTheBestRankedUsableLabels() throws IOException {
    Path csv =
        csv(
            "1,paypal.com",
            "2,abcd.com", // too short
            "3,online.com", // stopword
            "4,xn--pypal-4ve.com", // punycode
            "5,blogspot.com", // a public suffix, so not registrable
            "6,www.amazon.co.uk",
            "7,paypal.de", // label already there
            "8,under_score.com", // not in the alphabet
            "9," + "a".repeat(25) + ".com", // too long
            "10,g00gle-x.com",
            "11,later.com");
    Watchlist w = WatchlistBuilder.build(csv, "T1", 3, Set.of("online"));
    assertEquals(
        List.of(
            new Brand(0, "paypal", 1, 100),
            new Brand(1, "amazon", 6, 100),
            new Brand(2, "g00gle-x", 10, 100)),
        w.brands());
    // Every registrable domain has a fingerprint, brand or not; blogspot.com has none.
    assertArrayEquals(
        Stream.of(
                "paypal.com",
                "abcd.com",
                "online.com",
                "xn--pypal-4ve.com",
                "amazon.co.uk",
                "paypal.de",
                "under_score.com",
                "a".repeat(25) + ".com",
                "g00gle-x.com",
                "later.com")
            .mapToLong(Watchlist::fingerprint)
            .sorted()
            .toArray(),
        w.trancoRegistrableFingerprints());
  }

  @Test
  void bestRankWinsWhateverTheLineOrder() throws IOException {
    Watchlist w =
        WatchlistBuilder.build(csv("5,later.com", "9,paypal.com", "2,paypal.de"), "T", 9, Set.of());
    assertEquals(
        List.of(new Brand(0, "paypal", 2, 100), new Brand(1, "later", 5, 100)), w.brands());
  }

  @Test
  void tierIsTheSmallestSizeThatHoldsThePosition() throws IOException {
    String[] lines = new String[10_001];
    for (int i = 0; i < lines.length; i++) {
      lines[i] = (i + 1) + ",brand" + i + ".com";
    }
    List<Brand> b = WatchlistBuilder.build(csv(lines), "T", 200_000, Set.of()).brands();
    assertEquals(
        List.of(100, 100, 1_000, 1_000, 10_000, 10_000, 200_000),
        Stream.of(1, 100, 101, 1_000, 1_001, 10_000, 10_001)
            .map(p -> b.get(p - 1).tier())
            .toList());
  }

  @Test
  void saveAndLoadRoundTrip() throws IOException {
    Path list = csv("1,paypal.com", "2,amazon.com");
    Watchlist before = WatchlistBuilder.build(list, "T", 10, Set.of());
    Path json = dir.resolve("data/watchlist/w.json");
    before.save(json);
    assertArrayEquals(
        Hashing.sha256().hashBytes(Files.readAllBytes(json)).asBytes(), before.sha256());

    Watchlist after = Watchlist.load(json, list);
    assertEquals(before.brands(), after.brands());
    assertArrayEquals(before.sha256(), after.sha256());
    assertArrayEquals(
        before.trancoRegistrableFingerprints(), after.trancoRegistrableFingerprints());

    // Without an explicit path the list is expected in data/tranco.
    assertEquals(Reason.TRANCO_MISSING, reason(() -> Watchlist.load(json)));
    Files.createDirectories(dir.resolve("data/tranco"));
    Files.copy(list, dir.resolve("data/tranco/T.csv.gz"));
    assertEquals(before.brands(), Watchlist.load(json).brands());

    Path other = csv("1,paypal.com");
    assertEquals(Reason.TRANCO_MISMATCH, reason(() -> Watchlist.load(json, other)));
  }

  @Test
  void malformedInputIsRefused() throws IOException {
    for (String line : List.of("paypal.com", "x,paypal.com", ",paypal.com", "0,paypal.com")) {
      Path bad = csv(line);
      assertEquals(
          Reason.MALFORMED_TRANCO,
          reason(() -> WatchlistBuilder.build(bad, "T", 10, Set.of())),
          line);
    }
    Path json = dir.resolve("bad.json");
    for (String content : List.of("{", "[]", "{\"brands\": []}", "{\"brands\": [{\"id\": 0}]}")) {
      Files.writeString(json, content);
      assertEquals(Reason.MALFORMED_WATCHLIST, reason(() -> Watchlist.load(json, json)), content);
    }
  }

  @Test
  void committedWatchlistIsReproducible() {
    Watchlist committed = Watchlist.load(V0);
    Path list = DATA.resolve("tranco").resolve(committed.trancoListId() + ".csv.gz");
    Watchlist rebuilt =
        WatchlistBuilder.build(
            list, committed.trancoListId(), 10_000, WatchlistBuilder.defaultStopwords());
    assertEquals(10_000, committed.brands().size());
    assertEquals(committed.brands(), rebuilt.brands());
    assertArrayEquals(committed.sha256(), rebuilt.sha256());

    long[] fingerprints = committed.trancoRegistrableFingerprints();
    assertTrue(fingerprints.length > 900_000, "fingerprints: " + fingerprints.length);
    assertTrue(contains(fingerprints, "paypal.com"));
    assertFalse(contains(fingerprints, "login-paypal-secure.com"));
  }

  /** Pins the key: another one would silently give indexes that disagree between machines. */
  @Test
  void fingerprintsUseTheDocumentedSipHashKey() {
    long expected =
        Hashing.sipHash24(0x0706050403020100L, 0x0f0e0d0c0b0a0908L)
            .hashBytes("paypal.com".getBytes(StandardCharsets.US_ASCII))
            .asLong();
    assertEquals(expected, Watchlist.fingerprint("paypal.com"));
  }

  @Test
  void stopwordsAreUsableLabels() {
    Set<String> words = WatchlistBuilder.defaultStopwords();
    assertTrue(words.containsAll(Set.of("online", "global", "world", "store")));
    assertTrue(words.stream().allMatch(w -> w.matches("[a-z]{5,24}")));
    assertFalse(words.contains("paypal"));
  }

  private static boolean contains(long[] fingerprints, String domain) {
    return LongStream.of(fingerprints).anyMatch(f -> f == Watchlist.fingerprint(domain));
  }

  private static Reason reason(org.junit.jupiter.api.function.Executable e) {
    return assertThrows(WatchlistException.class, e).reason();
  }

  private Path csv(String... lines) throws IOException {
    Path file = Files.createTempFile(dir, "list", ".csv.gz");
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
      out.write(String.join("\r\n", Arrays.asList(lines)).getBytes(StandardCharsets.UTF_8));
    }
    return file;
  }
}
