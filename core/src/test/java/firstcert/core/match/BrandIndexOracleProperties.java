package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.match.MatchCases.Case;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.oracle.BruteForceOracle;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.statistics.StatisticsReport;

/**
 * The index against {@link BruteForceOracle} on random watchlists.
 *
 * <p>I1: every oracle match is among the index candidates. I2: the verified matches of the index
 * are exactly the oracle's. {@link DeleteKeyIndexProperties} has I1 for typos, and more of them,
 * {@link ApproxContainmentProperties} the same for APPROX.
 */
class BrandIndexOracleProperties {
  private static final Set<MatchType> EXACT = Set.of(MatchType.EXACT);
  private static final Set<MatchType> EXACT_AND_TYPO = Set.of(MatchType.EXACT, MatchType.TYPO);
  private static final Normalizer NORMALIZER = new Normalizer();

  @Property
  @StatisticsReport(StatisticsReport.StatisticsReportMode.OFF)
  void indexEqualsTheOracle(@ForAll("cases") Case c, @ForAll long base, @ForAll long key) {
    NormalizedName n = name(c.name());
    Set<String> listed = c.listed() ? Set.of(n.registrable()) : Set.of("listed.example.com");
    TrancoList list = TestWatchlists.list(listed.toArray(String[]::new));
    Watchlist w = TestWatchlists.of(c.brands());
    // Like BrandIndex.build, but with secrets that a failing try can be repeated with.
    BrandIndex index =
        new BrandIndex(
            w,
            ContainmentIndex.build(w, base | 1),
            DeleteKeyIndex.build(w, ~key, key),
            TrancoFilter.build(list, key, ~key));

    // The oracle gets the plain set, so that the fingerprint lookup is checked too.
    BruteForceOracle oracle = new BruteForceOracle(listed::contains);
    List<Match> all = oracle.match(n, w, EXACT_AND_TYPO);
    List<Match> expected = oracle.match(n, w, EXACT);
    // Without APPROX, which has names of its own: these are too long for its probes.
    List<Match> actual = index.matchExactAndTypo(n);

    assertCandidatesInclude(index, n, expected);
    assertEquals(new HashSet<>(all), new HashSet<>(actual), "I2");
    assertEquals(all.size(), actual.size(), "duplicate matches");
    assertEquals(new HashSet<>(expected), new HashSet<>(index.matchExact(n)), "matchExact");
    assertEquals(0, index.probeOverflows(), "the names must stay below the probe cap");
    List<Match> withApprox = index.match(n);
    assertEquals(actual, withApprox.subList(0, actual.size()), "APPROX must not cost a match");

    boolean lookalike = !n.ascii().equals(n.skeleton());
    Statistics.label("several matches")
        .collect(expected.size() > 1)
        .coverage(s -> s.check(true).percentage(p -> p > 30));
    Statistics.label("match in a non-ASCII name")
        .collect(lookalike && !expected.isEmpty())
        .coverage(s -> s.check(true).percentage(p -> p > 10));
    Statistics.label("matches overlap")
        .collect(overlap(expected))
        .coverage(s -> s.check(true).percentage(p -> p > 15));
  }

  /**
   * Past the probe cap the index may miss matches, but it reports nothing wrong, keeps the
   * registrable label and counts the name. The oracle has no cap.
   */
  @Example
  void aCappedNameGivesPartOfTheOracleMatches() {
    List<String> brands = new ArrayList<>(List.of("paypal"));
    for (int length = MatchCases.MIN_BRAND; length <= MatchCases.MAX_BRAND; length++) {
      brands.add("z".repeat(length));
    }
    BrandIndex index = TestWatchlists.index(brands);
    // One ae ligature is two skeleton characters, so these labels have 90.
    String padding = String.join(".", Collections.nCopies(3, "\u00e6".repeat(45)));
    NormalizedName n = name("paypal." + padding + ".paypal-x.com");

    Match hidden = new Match(0, 0, 0, 6, MatchType.EXACT, 0);
    Match registrable = new Match(0, 4, 0, 6, MatchType.EXACT, 0);
    assertEquals(
        List.of(hidden, registrable),
        new BruteForceOracle(index::isTrancoDomain).match(n, index.watchlist(), EXACT));
    assertEquals(List.of(registrable), index.match(n));
    assertEquals(1, index.probeOverflows());
  }

  private static void assertCandidatesInclude(
      BrandIndex index, NormalizedName n, List<Match> matches) {
    String[] labels = n.skeleton().split("\\.", -1);
    for (int i = 0; i < labels.length; i++) {
      Set<List<Integer>> candidates = new HashSet<>();
      index
          .containment()
          .candidates(
              labels[i].getBytes(StandardCharsets.US_ASCII),
              c ->
                  candidates.add(
                      List.of(
                          ContainmentIndex.candidateBrand(c), ContainmentIndex.candidateStart(c))));
      for (Match m : matches) {
        assertTrue(
            m.labelIndex() != i || candidates.contains(List.of(m.brandId(), m.start())),
            () -> "I1: " + m);
      }
    }
  }

  private static NormalizedName name(String raw) {
    return assertInstanceOf(Normalized.class, NORMALIZER.normalize(raw), raw).name();
  }

  private static boolean overlap(List<Match> matches) {
    for (Match a : matches) {
      for (Match b : matches) {
        if (!a.equals(b)
            && a.labelIndex() == b.labelIndex()
            && a.start() < b.end()
            && b.start() < a.end()) {
          return true;
        }
      }
    }
    return false;
  }

  @Provide
  Arbitrary<Case> cases() {
    return MatchCases.cases();
  }
}
