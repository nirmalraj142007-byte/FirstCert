package firstcert.app.eval;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.eval.Listings.Counts;
import firstcert.app.eval.Positives.Feed;
import firstcert.app.eval.Tuner.Slice;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.FeatureExtractor;
import firstcert.core.score.PieceFeatures;
import firstcert.core.score.WeightConfig;
import firstcert.core.watchlist.TrancoList;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The files for training scorer v2 and for its test. */
class DatasetTest {
  private static final Instant FROM = Instant.parse("2026-12-10T00:00:00Z");
  private static final String ROWS =
      "host,url_sha256,first_seen,polled_at,scheduled_at,ct_only,company,source_version\n";
  private static final String FIRST_POLL = "2026-12-25T16:00:00Z";
  private static final String LATER_POLL = "2026-12-26T16:00:00Z";

  private final Path dir;

  DatasetTest(@TempDir Path dir) {
    this.dir = dir;
  }

  /** One file with one entry for each list of names, a minute apart. */
  private Slice slice(List<List<String>> entries) throws IOException {
    Path file = dir.resolve("a.slice.gz");
    try (SliceFile.Writer w = new SliceFile.Writer(Files.newOutputStream(file), "log", 0, 1)) {
      for (int i = 0; i < entries.size(); i++) {
        byte[] hash = new byte[32];
        hash[0] = (byte) i;
        w.write(new SliceEntry(i, FROM.toEpochMilli() + i * 60_000L, hash, entries.get(i)));
      }
      w.finish(0);
    }
    return new Slice(
        "log", List.of(file), FROM.toEpochMilli(), FROM.toEpochMilli() + 6 * 3_600_000);
  }

  @Test
  void everyNameIsWrittenOnce() throws IOException {
    Slice slice =
        slice(
            List.of(
                List.of("*.Example.com", "example.com", "b.example.com"),
                List.of("example.com.", "other.co.uk", "not a name")));
    Path out = dir.resolve("names.tsv");
    assertEquals(new SliceNames.Counts(2, 3), SliceNames.write(List.of(slice), 2, 1 << 10, out));
    assertEquals(
        List.of(
            "example.com\tb.example.com", "example.com\texample.com", "other.co.uk\tother.co.uk"),
        Files.readAllLines(out).stream().sorted().toList());
  }

  @Test
  void theSetOfNamesKeepsEveryNameUntilItIsTooFull() {
    SliceNames.Seen seen = new SliceNames.Seen(1 << 10);
    for (int i = 0; i < 700; i++) {
      assertTrue(seen.add("n" + i));
    }
    for (int i = 0; i < 700; i++) {
      assertFalse(seen.add("n" + i));
    }
  }

  private void feed(String store, String source, String... rows) throws IOException {
    Path file = dir.resolve(store).resolve("data").resolve(source).resolve("2026-12-25/1552.csv");
    Files.createDirectories(file.getParent());
    Files.writeString(file, ROWS + String.join("", rows));
  }

  private static String row(String host, String firstSeen, String polledAt, String ctOnly) {
    return String.join(",", host, "0", firstSeen, polledAt, polledAt, ctOnly, "x", "\n");
  }

  private static String row(String host, String firstSeen) {
    return row(host, firstSeen, FIRST_POLL, "false");
  }

  @Test
  void listingsAreSplitByTheirEarliestTime() throws IOException {
    feed(
        "public",
        "phishunt",
        row("a.train.com", "2026-12-09T23:59:59Z"),
        row("both.com", "2026-01-01T00:00:00Z"),
        row("ct-only.com", "2026-05-01T00:00:00Z", FIRST_POLL, "true"),
        row("popular.org", "2026-05-01T00:00:00Z"),
        row("bad.vercel.app", "2026-12-10T00:00:00Z"));
    feed(
        "public",
        "certpl",
        row("polish.com", "2026-12-11T00:00:00Z"),
        // The earliest listing decides, whichever feed has it.
        row("early.com", "2026-12-01T00:00:00Z"));
    feed(
        "private",
        "phishtank",
        row("both.com", "2026-02-01T00:00:00Z"),
        row("old.com", "2025-12-31T23:59:59Z"),
        row("old.com", "2026-03-01T00:00:00Z"),
        row("early.com", "2026-12-12T00:00:00Z"),
        row("late.com", "2026-12-28T00:00:00Z"));
    feed(
        "private",
        "phishstats",
        row("x.test.com", "2026-12-27T23:59:59Z"),
        row("not-a-training-feed.com", "2026-12-01T00:00:00Z"));
    Files.createDirectories(dir.resolve("private/data/phishstats_titles"));
    feed(
        "private",
        "openphish",
        row("unknown.com", "", FIRST_POLL, ""),
        row("y.test.com", "", LATER_POLL, ""));
    String polls =
        "scheduled_at,polled_at,source,status,rows_feed,rows_new,backfill,resolution_s\n";
    Files.writeString(dir.resolve("public/data/polls.csv"), polls);
    Files.writeString(
        dir.resolve("private/data/polls.csv"),
        polls + FIRST_POLL + "," + FIRST_POLL + ",openphish,ok,1,1,true,\n");
    Path csv = dir.resolve("list.csv.gz");
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(csv))) {
      out.write("1,popular.org\r\n".getBytes(StandardCharsets.UTF_8));
    }

    Counts counts =
        Listings.write(dir.resolve("public"), dir.resolve("private"), TrancoList.read(csv), dir);
    assertEquals(
        new Counts(
            11,
            2,
            Map.of(Feed.PHISHUNT, 2, Feed.PHISHTANK, 1),
            2,
            Map.of(Feed.PHISHUNT, 1, Feed.PHISHSTATS, 1, Feed.OPENPHISH, 1),
            1,
            1),
        counts);
    assertEquals(
        List.of("both.com\tboth.com", "train.com\ta.train.com"),
        Files.readAllLines(dir.resolve("train.tsv")));
    assertEquals(
        List.of("bad.vercel.app\tbad.vercel.app", "test.com\tx.test.com", "test.com\ty.test.com"),
        Files.readAllLines(dir.resolve("test.tsv")));
    assertEquals(
        List.of("bad.vercel.app\tPHISHUNT\ttrue", "test.com\tOPENPHISH,PHISHSTATS\tfalse"),
        Files.readAllLines(dir.resolve("test_domains.tsv")));
    assertTrue(Files.readAllLines(dir.resolve("listed.txt")).contains("popular.org"));
  }

  @Test
  void featureRecordsHaveTheLayoutThatPythonReads() throws IOException {
    Path names = dir.resolve("names.tsv");
    Path listed = dir.resolve("listed.txt");
    Path positives = dir.resolve("train.tsv");
    Files.write(names, List.of("paypal-1.net\tpaypal-1.net", "listed.com\tpaypal.listed.com"));
    Files.write(listed, List.of("listed.com"));
    Files.write(positives, List.of("evil.shop\tpaypal.login.evil.shop"));
    FeatureExtractor extractor =
        FeatureExtractor.forTraining(
            PipelineFixtures.UNTUNED,
            Path.of("../config/service-labels.txt"),
            PipelineFixtures.INDEX.watchlist());
    Path out = dir.resolve("features.bin");
    long records =
        FeatureFile.write(PipelineFixtures.INDEX, extractor, names, listed, positives, 2, out);

    byte[] bytes = Files.readAllBytes(out);
    assertEquals(records * FeatureFile.RECORD_BYTES, bytes.length);
    int paypal =
        PipelineFixtures.INDEX.watchlist().brands().stream()
            .filter(b -> b.label().equals("paypal"))
            .findFirst()
            .orElseThrow()
            .id();
    ByteBuffer in = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    List<String> suffixes = Files.readAllLines(dir.resolve("features.bin.suffixes"));
    assertEquals(List.of("shop", "net"), suffixes);
    int exact = 0;
    while (in.hasRemaining()) {
      long domain = in.getLong();
      int brand = in.getInt();
      int suffix = in.getInt();
      byte[] steps = new byte[8];
      in.get(steps);
      boolean positive = steps[7] == 1;
      assertEquals(FeatureFile.domainHash(positive ? "evil.shop" : "paypal-1.net"), domain);
      assertEquals(positive ? 0 : 1, suffix);
      if (brand == paypal && steps[0] == 0) {
        exact++;
        // class, place, keyword, digits, hyphens, length, suppressed, listed
        assertEquals(
            positive ? "[0, 2, 1, 0, 0, 6, 0, 1]" : "[0, 1, 0, 1, 1, 8, 0, 0]",
            Arrays.toString(steps));
      }
    }
    assertEquals(2, exact);
  }

  @Test
  void theTableOfListings() throws IOException {
    feed(
        "public",
        "phishunt",
        row("a.x.com", "2026-12-09T00:00:00Z"),
        row("a.x.com", "2026-12-08T00:00:00Z"),
        row("ct-only.com", "2026-05-01T00:00:00Z", FIRST_POLL, "true"),
        row("popular.org", "2026-05-01T00:00:00Z"));
    feed("public", "certpl");
    feed("private", "phishtank", row("bad.vercel.app", "2026-12-10T00:00:00Z"));
    feed("private", "phishstats");
    Files.createDirectories(dir.resolve("private/data/phishstats_titles"));
    // Our polls of OpenPhish do not count.
    feed("private", "openphish", row("polled.com", "", FIRST_POLL, ""));
    Path history = dir.resolve("openphish.tsv");
    Files.write(
        history,
        List.of(
            "first.net\t1970-01-01T00:00:09Z\t",
            "www.x.com\t1970-01-01T00:00:20Z\t1970-01-01T00:00:08Z",
            "192.0.2.1\t1970-01-01T00:00:20Z\t1970-01-01T00:00:08Z"));
    Path csv = dir.resolve("list.csv.gz");
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(csv))) {
      out.write("1,popular.org\r\n".getBytes(StandardCharsets.UTF_8));
    }
    Path out = dir.resolve("listings.tsv");
    assertEquals(
        Map.of(Feed.PHISHUNT, 2, Feed.PHISHTANK, 1, Feed.OPENPHISH, 2),
        ListingTable.write(
            dir.resolve("public"), dir.resolve("private"), history, TrancoList.read(csv), out));
    long eighth = Instant.parse("2026-12-08T00:00:00Z").toEpochMilli();
    long tenth = Instant.parse("2026-12-10T00:00:00Z").toEpochMilli();
    long may = Instant.parse("2026-05-01T00:00:00Z").toEpochMilli();
    assertEquals(
        List.of(
            "bad.vercel.app\tbad.vercel.app\tPHISHTANK\t" + tenth + "\t" + tenth + "\t0\t1",
            "first.net\tfirst.net\tOPENPHISH\t9000\t0\t0\t0",
            "popular.org\tpopular.org\tPHISHUNT\t" + may + "\t" + may + "\t1\t0",
            "x.com\ta.x.com\tPHISHUNT\t" + eighth + "\t" + eighth + "\t0\t0",
            "x.com\twww.x.com\tOPENPHISH\t20000\t8000\t0\t0"),
        Files.readAllLines(out));
  }

  @Test
  void theFirstEntryOfEveryDomain() throws IOException {
    Slice slice =
        slice(
            List.of(
                List.of("a.com", "x.vercel.app"), List.of("b.a.com", "c.org"), List.of("c.org")));
    Path out = dir.resolve("domains.tsv");
    assertEquals(3, SliceDomains.write(List.of(slice), 2, out));
    long t = FROM.toEpochMilli();
    assertEquals(
        List.of(
            "a.com\t" + t + "\t0", "c.org\t" + (t + 60_000) + "\t0", "x.vercel.app\t" + t + "\t1"),
        Files.readAllLines(out));
  }

  @Test
  void oneCertificateStoresOneDomainOfABrand() throws IOException {
    // Both logins match the same brands, so the certificate stores the better one only.
    Slice slice =
        slice(
            List.of(
                List.of("paypal-login.com", "paypalx.net", "unlisted.example"),
                List.of("paypal-login.org")));
    Path out = dir.resolve("stored.tsv");
    int domains =
        StoredDomains.write(
            PipelineFixtures.INDEX, PipelineFixtures.SCORER, List.of(slice), 2, out);
    Map<String, String[]> found =
        Files.readAllLines(out).stream()
            .map(l -> l.split("\t", -1))
            .collect(Collectors.toMap(f -> f[0], f -> f));
    assertEquals(domains, found.size());
    for (String kept : List.of("paypal-login.com", "paypal-login.org")) {
      String[] f = Objects.requireNonNull(found.get(kept));
      assertEquals(f[1], f[2], kept);
    }
    String[] lost = Objects.requireNonNull(found.get("paypalx.net"));
    assertTrue(Double.parseDouble(lost[1]) >= PipelineFixtures.SCORER.scoreFloor());
    assertEquals("", lost[2]);
  }

  @Test
  void theFeaturesOfEveryLineInOrder() throws IOException {
    PieceFeatures features =
        PieceFeatures.forTraining(
            WeightConfig.load(Path.of("../config/scorer-v2.json")),
            PipelineFixtures.INDEX.watchlist());
    List<String> lines =
        new ArrayList<>(List.of("a.com\ta.com", "a.com\twww.a.com", "a.com\tx.a.com"));
    lines.add("b.com\tnot a name");
    for (int i = 0; i < 12_000; i++) {
      lines.add("d" + i + ".net\tpaypal.d" + i + ".net");
    }
    Path names = dir.resolve("names.tsv");
    Files.write(names, lines);
    Path out = dir.resolve("pieces.bin");
    assertEquals(12_002, PieceFile.write(PipelineFixtures.INDEX, features, names, 3, out));

    ByteBuffer counts =
        ByteBuffer.wrap(Files.readAllBytes(dir.resolve("pieces.bin.counts")))
            .order(ByteOrder.LITTLE_ENDIAN);
    ByteBuffer values = ByteBuffer.wrap(Files.readAllBytes(out)).order(ByteOrder.LITTLE_ENDIAN);
    Normalizer normalizer = new Normalizer();
    for (int i = 0; i < lines.size(); i++) {
      int count = counts.getInt();
      if (i == 1 || i == 3) { // the same features as the line before it, and no name
        assertEquals(0, count);
        continue;
      }
      NormalizedName n =
          assertInstanceOf(Normalized.class, normalizer.normalize(lines.get(i).split("\t", -1)[1]))
              .name();
      int[] expected = features.of(n, PipelineFixtures.INDEX.match(n)).features();
      int[] given = new int[count];
      for (int k = 0; k < count; k++) {
        given[k] = values.getInt();
      }
      assertArrayEquals(expected, given);
    }
    assertFalse(counts.hasRemaining() || values.hasRemaining());
  }

  @Test
  void theBestScoreOfEveryDomain() throws IOException {
    Path names = dir.resolve("names.tsv");
    Files.write(
        names,
        List.of(
            "paypal-x.com\tpaypal-x.com",
            "paypal-x.com\tpaypal-login.paypal-x.com",
            "nothing-here.zz\tbad name"));
    Path out = dir.resolve("scores.tsv");
    assertEquals(
        1, DomainScores.write(PipelineFixtures.INDEX, PipelineFixtures.SCORER, names, 2, out));
    String[] line = Files.readString(out).strip().split("\t", -1);
    assertEquals("paypal-x.com", line[0]);
    assertEquals("paypal", line[3]);
  }

  @Test
  void theFloorStopsAtTheFirstStepWithFewEnoughRows() throws IOException {
    Slice slice = slice(List.of(List.of("paypal-login.com"), List.of("paypal-login.com")));
    List<FloorRule.Step> steps =
        FloorRule.apply(PipelineFixtures.INDEX, PipelineFixtures.SCORER, List.of(slice), 2);
    assertEquals(1, steps.size());
    assertEquals(0.10, steps.getFirst().floor());
    assertEquals(1, steps.getFirst().domainsInSlice());
    // Two entries in a quarter of a day, each with the same brands.
    assertEquals(0, steps.getFirst().rowsPerDay() % 8);
  }

  @Test
  void theHighestStepIsTheLastFloorThatTheScoreReaches() {
    Random random = new Random(42);
    for (int i = 0; i < 100_000; i++) {
      int near = random.nextInt(900);
      double score = i % 2 == 0 ? FloorRule.floor(near) : 0.1 + random.nextDouble() * 40;
      int step = FloorRule.highestStep(score);
      assertTrue(score >= FloorRule.floor(step) && score < FloorRule.floor(step + 1));
    }
  }
}
