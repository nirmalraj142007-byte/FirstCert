package firstcert.app.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import firstcert.app.eval.Tuner.ClassRate;
import firstcert.app.eval.Tuner.Outcome;
import firstcert.app.eval.Tuner.Slice;
import firstcert.app.eval.Tuner.Variant;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.core.match.BrandIndex;
import firstcert.core.match.MatchType;
import firstcert.core.score.MatchClass;
import firstcert.core.score.RankWeight;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Slices of six hours in two logs, so that 500 alerts are 2,000 a day. */
@SuppressWarnings("NullAway.Init") // set in buildIndex
class TunerTest {
  private static final long FROM = Instant.parse("2026-12-10T00:00:00Z").toEpochMilli();
  private static final long TO = Instant.parse("2026-12-10T06:00:00Z").toEpochMilli();

  private static final List<RankWeight> RANK_WEIGHTS = List.of(RankWeight.V0, RankWeight.V1);

  @TempDir Path dir;
  private BrandIndex index;

  @BeforeEach
  void buildIndex() throws IOException {
    Path csv = dir.resolve("list.csv.gz");
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(csv))) {
      out.write("1,example.org\r\n".getBytes(StandardCharsets.UTF_8));
    }
    TrancoList list = TrancoList.read(csv);
    index =
        BrandIndex.build(
            new Watchlist(
                List.of(
                    new Brand(0, "paypal", 91, 100),
                    new Brand(1, "wasabi", 1_001, 10_000),
                    new Brand(2, "zalando", 1_000, 1_000),
                    new Brand(3, "icloud", 50, 100),
                    new Brand(4, "netflix", 40, 100)),
                "TEST",
                list.fileSha256()),
            list);
  }

  /** {@code count} names that differ in a number at %d. */
  private static List<String> names(int count, String pattern) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      out.add(pattern.formatted(i));
    }
    return out;
  }

  /** One entry per name, in turns in the two logs, and entries outside the time in both. */
  private Outcome tune(List<List<String>> groups) throws IOException {
    List<String> names = groups.stream().flatMap(List::stream).toList();
    List<Slice> slices = new ArrayList<>();
    for (int log = 0; log < 2; log++) {
      String logName = "log" + log;
      Path file = dir.resolve(logName + ".slice.gz");
      try (SliceFile.Writer w = new SliceFile.Writer(Files.newOutputStream(file), logName, 0, 1)) {
        w.write(entry(-1, FROM - 1, "paypal-early.com"));
        for (int i = log; i < names.size(); i += 2) {
          w.write(entry(i, FROM + i, names.get(i)));
        }
        w.write(entry(names.size(), TO, "paypal-late.com"));
        w.finish(0);
      }
      slices.add(new Slice(logName, List.of(file), FROM, TO));
    }
    return new Tuner(index, PipelineFixtures.UNTUNED, RANK_WEIGHTS, slices, 2).tune();
  }

  private static SliceEntry entry(long index, long time, String name) {
    return new SliceEntry(index, time, new byte[32], List.of(name, "*." + name));
  }

  private static Variant v0(Outcome o) {
    return Objects.requireNonNull(o.variants().get(RankWeight.V0));
  }

  private static List<Long> totals(Variant o) {
    return o.steps().stream().map(Tuner.AlertsPerDay::total).toList();
  }

  @Test
  void theRulesLookAtAlertsPerDayOfBothLogsAndStrictlyAboveTheLimit() throws IOException {
    Outcome o =
        tune(
            List.of(
                names(501, "wasabi-q%d.com"), // 2,004 a day, rank 1,001: a stopword
                names(600, "zalando-q%d.com"), // more, but rank 1,000
                names(501, "cloud-q%d.com"), // 2,004 a day as a typo of icloud
                names(500, "netflux-q%d.com"), // exactly 2,000
                names(10, "qpaypa1q%d.com")));
    assertEquals(4, o.slicesPerDay());
    assertEquals(Map.of("log0", 1_056L, "log1", 1_056L), o.entries());
    assertEquals(2_112, o.names());
    Variant v = v0(o);
    assertEquals(List.of(8_448L, 6_444L, 4_440L, 4_440L), totals(v));
    assertEquals(
        Map.of(MatchType.EXACT, 2_400L, MatchType.TYPO, 2_000L, MatchType.APPROX, 40L),
        v.steps().getLast().both());
    assertEquals(Map.of("wasabi", Set.of(MatchClass.EXACT_WORD)), o.suppressed());
    assertEquals(Set.of("cloud"), v.ordinaryWords());
    assertEquals(6, v.approxMinBrandLength());
    assertEquals(0.1, v.scoreFloor());
    ClassRate first = o.classes().getFirst();
    assertEquals("zalando", first.brand());
    assertEquals(MatchClass.EXACT_WORD, first.matchClass());
    assertFalse(first.suppressed());
    assertEquals(600 / 0.002112, first.perMillionNames(), 1e-6);
  }

  @Test
  void ruleOneSuppressesOnlyTheClassesOverTheLimit() throws IOException {
    Outcome o =
        tune(
            List.of(
                names(501, "xwasabiq%d.com"), // inside a word: over
                names(500, "wasabi-q%d.com"), // a whole word: exactly at the limit
                names(501, "wasabo-q%d.com"), // a typo: over
                names(20, "qwasab1q%d.com"), // approximate
                names(10, "zalando-q%d.com")));
    assertEquals(
        Map.of("wasabi", Set.of(MatchClass.EXACT_INSIDE, MatchClass.TYPO)), o.suppressed());
    assertEquals(
        Map.of(MatchType.EXACT, 2_040L, MatchType.TYPO, 0L, MatchType.APPROX, 80L),
        v0(o).steps().get(1).both());
  }

  @Test
  void anEntryWithTwoClassesCountsOnceInEach() throws IOException {
    // The same entry has a whole word twice and one inside a word; the best alert is one.
    Outcome o = tune(List.of(names(501, "wasabi.wasabi.xwasabiq.shop%d.com")));
    assertEquals(
        Map.of("wasabi", Set.of(MatchClass.EXACT_WORD, MatchClass.EXACT_INSIDE)), o.suppressed());
    assertEquals(List.of(2_004L, 0L, 0L, 0L), totals(v0(o)));
    assertEquals(
        List.of(2_004L, 2_004L), o.classes().stream().map(ClassRate::alertsPerDay).toList());
  }

  @Test
  void theRankWeightsAreTunedSeparately() throws IOException {
    // Inside a word at rank 1,000: 0.2 with V0 and 0.7 * 0.6 = 0.42 with V1.
    Outcome o = tune(List.of(names(12_501, "xzalandoq%d.com"), names(10, "paypal-q%d.com")));
    assertEquals(0.2, v0(o).scoreFloor());
    Variant v1 = Objects.requireNonNull(o.variants().get(RankWeight.V1));
    assertEquals(0.45, v1.scoreFloor());
    assertEquals(10, v1.domains().size());
  }

  @Test
  void theMinimumLengthRisesOnlyAboveHalf() throws IOException {
    Outcome half = tune(List.of(names(10, "qpaypa1q%d.com"), names(10, "paypal-q%d.com")));
    assertEquals(6, v0(half).approxMinBrandLength());
    assertEquals(List.of(80L, 80L, 80L, 80L), totals(v0(half)));

    Outcome more = tune(List.of(names(11, "qpaypa1q%d.com"), names(10, "paypal-q%d.com")));
    assertEquals(7, v0(more).approxMinBrandLength());
    assertEquals(List.of(84L, 84L, 84L, 40L), totals(v0(more)));
  }

  @Test
  void theFloorIsTheLowestThatLeavesFiftyThousandRows() throws IOException {
    // A brand inside a word: 1 / log10(1009) * 0.6 = 0.1997. The others score 0.5 + 0.05.
    List<String> low = names(12_490, "xzalandoq%d.com");
    Variant fits = v0(tune(List.of(low, names(10, "paypal-q%d.com"))));
    assertEquals(0.1, fits.scoreFloor());

    List<String> sameDomain = names(11, "h%d.paypal-shop.com");
    Variant o = v0(tune(List.of(low, sameDomain)));
    assertEquals(0.2, o.scoreFloor());
    Tuner.FloorRow chosen = o.floors().get(2);
    assertEquals(Map.of("log0", 24L, "log1", 20L, "both", 44L), chosen.rowsPerDay());
    assertEquals(Map.of("log0", 1L, "log1", 1L, "both", 1L), chosen.domainsInSlice());
    assertEquals(50_004, o.floors().getFirst().rowsPerDay().get("both"));
    assertEquals("paypal-shop.com", o.top().getFirst().registrable());
    assertEquals(
        List.of("paypal-shop.com"), o.domains().stream().map(AlertCandidate::registrable).toList());
  }
}
