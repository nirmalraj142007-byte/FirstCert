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
 * The typo path against {@link BruteForceOracle}, on names made of brands with a few edits.
 *
 * <p>I1: every oracle match is among the candidates of its token. I2: the index reports exactly the
 * oracle's matches.
 */
class DeleteKeyIndexProperties {
  private static final Normalizer NORMALIZER = new Normalizer();

  @Property
  @StatisticsReport(StatisticsReport.StatisticsReportMode.OFF)
  void typosEqualTheOracle(@ForAll("typoCases") Case c, @ForAll long k0, @ForAll long k1) {
    NormalizedName n =
        assertInstanceOf(Normalized.class, NORMALIZER.normalize(c.name()), c.name()).name();
    Watchlist w = TestWatchlists.of(c.brands());
    DeleteKeyIndex deleteKeys = DeleteKeyIndex.build(w, k0, k1);
    // Like BrandIndex.build, but with secrets that a failing try can be repeated with.
    BrandIndex index =
        new BrandIndex(
            w,
            ContainmentIndex.build(w, k0 | 1),
            deleteKeys,
            TrancoFilter.build(TestWatchlists.list(), k0, k1));
    assertTrue(2 * deleteKeys.keys() <= deleteKeys.table.length);

    List<Match> expected =
        new BruteForceOracle(d -> false).match(n, w, Set.of(MatchType.EXACT, MatchType.TYPO));
    String label = n.skeleton().split("\\.", -1)[n.subdomainLabels().size()];
    List<Match> typos = expected.stream().filter(m -> m.type() == MatchType.TYPO).toList();
    for (Match m : typos) {
      byte[] token = label.substring(m.start(), m.end()).getBytes(StandardCharsets.US_ASCII);
      assertTrue(
          Arrays.binarySearch(deleteKeys.candidates(token), m.brandId()) >= 0, () -> "I1: " + m);
    }
    List<Match> actual = index.matchExactAndTypo(n);
    assertEquals(new HashSet<>(expected), new HashSet<>(actual), "I2");
    assertEquals(expected.size(), actual.size(), "duplicate matches");
    assertEquals(0, index.probeOverflows(), "the names must stay below the probe cap");

    cover("one edit", typos.stream().anyMatch(m -> m.distance() == 1), 25);
    cover("two edits", typos.stream().anyMatch(m -> m.distance() == 2), 12);
    cover("several typos", typos.size() > 1, 8);
    cover("exact and typo", !typos.isEmpty() && typos.size() < expected.size(), 10);
    cover("typo of a part", typos.stream().anyMatch(m -> m.end() - m.start() < label.length()), 10);
    cover("no typo", typos.isEmpty(), 10);
    cover("typo in a non-ASCII name", !n.ascii().equals(n.skeleton()) && !typos.isEmpty(), 5);
  }

  private static void cover(String label, boolean value, double percent) {
    Statistics.label(label)
        .collect(value)
        .coverage(s -> s.check(true).percentage(p -> p > percent));
  }

  @Provide
  Arbitrary<Case> typoCases() {
    return MatchCases.typoCases();
  }
}
