package firstcert.core.baseline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import firstcert.core.match.Match;
import firstcert.core.match.MatchCases;
import firstcert.core.match.MatchCases.Case;
import firstcert.core.match.MatchType;
import firstcert.core.match.TestWatchlists;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.oracle.BruteForceOracle;
import firstcert.core.watchlist.Watchlist;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.statistics.StatisticsReport;

/** Both baselines against {@link BruteForceOracle}, on the cases of the brand index test. */
class BaselineOracleProperties {
  private static final Normalizer NORMALIZER = new Normalizer();

  @Property
  @StatisticsReport(StatisticsReport.StatisticsReportMode.OFF)
  void baselinesEqualTheOracle(@ForAll("cases") Case c) {
    NormalizedName n = name(c.name());
    Set<String> listed = c.listed() ? Set.of(n.registrable()) : Set.of("listed.example.com");
    Watchlist w = TestWatchlists.of(c.brands());

    List<Match> expected =
        new BruteForceOracle(listed::contains).match(n, w, Set.of(MatchType.EXACT));
    List<Match> naive = new NaiveMatcher(w, listed::contains).matchExact(n);
    List<Match> ahoCorasick = new AhoCorasickMatcher(w, listed::contains).matchExact(n);

    assertEquals(new HashSet<>(expected), new HashSet<>(naive), "naive");
    assertEquals(expected.size(), naive.size(), "naive duplicates");
    assertEquals(new HashSet<>(expected), new HashSet<>(ahoCorasick), "Aho-Corasick");
    assertEquals(expected.size(), ahoCorasick.size(), "Aho-Corasick duplicates");

    Statistics.label("several matches")
        .collect(expected.size() > 1)
        .coverage(s -> s.check(true).percentage(p -> p > 30));
    Statistics.label("match in a non-ASCII name")
        .collect(!n.ascii().equals(n.skeleton()) && !expected.isEmpty())
        .coverage(s -> s.check(true).percentage(p -> p > 10));
  }

  @Property
  void naiveTyposEqualTheOracle(@ForAll("typoCases") Case c) {
    NormalizedName n = name(c.name());
    Watchlist w = TestWatchlists.of(c.brands());
    List<Match> expected = new BruteForceOracle(d -> false).match(n, w, Set.of(MatchType.TYPO));
    List<Match> naive = new NaiveMatcher(w, d -> false).matchTypo(n);
    assertEquals(new HashSet<>(expected), new HashSet<>(naive));
    assertEquals(expected.size(), naive.size(), "duplicates");
  }

  @Provide
  Arbitrary<Case> cases() {
    return MatchCases.cases();
  }

  @Provide
  Arbitrary<Case> typoCases() {
    return MatchCases.typoCases();
  }

  private static NormalizedName name(String raw) {
    return assertInstanceOf(Normalized.class, NORMALIZER.normalize(raw), raw).name();
  }
}
