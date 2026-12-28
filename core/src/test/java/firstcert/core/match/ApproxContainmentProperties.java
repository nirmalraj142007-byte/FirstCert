package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.match.MatchCases.Case;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.oracle.BruteForceOracle;
import firstcert.core.watchlist.Watchlist;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.statistics.StatisticsReport;

/**
 * The approximate search against {@link BruteForceOracle}, on labels made of other text, a brand
 * with an edit, and other text.
 *
 * <p>I1: every oracle match is among the candidates of its label. I2: the index reports exactly the
 * oracle's matches, of all three kinds together.
 */
class ApproxContainmentProperties {
  private static final Normalizer NORMALIZER = new Normalizer();

  @Property
  @StatisticsReport(StatisticsReport.StatisticsReportMode.OFF)
  void approxEqualsTheOracle(@ForAll("approxCases") Case c, @ForAll long k0, @ForAll long k1) {
    NormalizedName n =
        assertInstanceOf(Normalized.class, NORMALIZER.normalize(c.name()), c.name()).name();
    Watchlist w = TestWatchlists.of(c.brands());
    // Like BrandIndex.build, but with secrets that a failing try can be repeated with.
    BrandIndex index =
        new BrandIndex(
            w,
            ContainmentIndex.build(w, k0 | 1),
            DeleteKeyIndex.build(w, k0, k1),
            TrancoFilter.build(TestWatchlists.list(), k0, k1));

    List<Match> expected = new BruteForceOracle(d -> false).match(n, w, Set.of(MatchType.values()));
    List<Match> approx = expected.stream().filter(m -> m.type() == MatchType.APPROX).toList();
    String[] labels = n.skeleton().split("\\.", -1);
    for (Match m : approx) {
      int[] candidates =
          index
              .deleteKeys()
              .windowCandidates(labels[m.labelIndex()].getBytes(StandardCharsets.US_ASCII));
      assertTrue(Arrays.binarySearch(candidates, m.brandId()) >= 0, () -> "I1: " + m);
    }
    List<Match> actual = index.match(n);
    assertEquals(new HashSet<>(expected), new HashSet<>(actual), "I2");
    assertEquals(expected.size(), actual.size(), "duplicate matches");
    assertEquals(0, index.probeOverflows(), "the names must stay below the probe cap");

    int registrable = n.subdomainLabels().size();
    cover("no approx", approx.isEmpty(), 10);
    cover("several approx", approx.size() > 1, 10);
    cover("same length", approx.stream().anyMatch(m -> longer(c, m) == 0), 25);
    cover("one longer", approx.stream().anyMatch(m -> longer(c, m) == 1), 3);
    cover("one shorter", approx.stream().anyMatch(m -> longer(c, m) == -1), 8);
    cover("at the start", approx.stream().anyMatch(m -> m.start() == 0), 10);
    cover(
        "at the end",
        approx.stream().anyMatch(m -> m.end() == labels[m.labelIndex()].length()),
        10);
    cover(
        "shorter at the end",
        approx.stream()
            .anyMatch(m -> longer(c, m) == -1 && m.end() == labels[m.labelIndex()].length()),
        2);
    cover("in a subdomain", approx.stream().anyMatch(m -> m.labelIndex() < registrable), 8);
    cover("approx next to better ones", !approx.isEmpty() && approx.size() < expected.size(), 5);
    cover("in a non-ASCII name", !n.ascii().equals(n.skeleton()) && !approx.isEmpty(), 5);
  }

  /** How much longer than the brand the matched part is. */
  private static int longer(Case c, Match m) {
    return m.end() - m.start() - c.brands().get(m.brandId()).length();
  }

  private static void cover(String label, boolean value, double percent) {
    Statistics.label(label)
        .collect(value)
        .coverage(s -> s.check(true).percentage(p -> p > percent));
  }

  @Provide
  Arbitrary<Case> approxCases() {
    return MatchCases.approxCases();
  }
}
