package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Assume;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.statistics.StatisticsReport;

/** The oracle is a plain String.indexOf loop over the same labels and brands. */
class ContainmentProperties {
  /** The committed 10,000 brands, without the Tranco exclusion (tested in WatchlistTest). */
  private static final Watchlist V0 = withoutTranco(Watchlist.load(TestWatchlists.V0));

  private static final BrandIndex V0_INDEX = BrandIndex.build(V0);

  private final Normalizer normalizer = new Normalizer();

  @Property
  @StatisticsReport(StatisticsReport.StatisticsReportMode.OFF)
  void matchesOfRealisticNamesEqualTheOracle(@ForAll("names") String raw) {
    Assume.that(normalizer.normalize(raw) instanceof Normalized);
    NormalizedName n = ((Normalized) normalizer.normalize(raw)).name();
    String[] labels = n.skeleton().split("\\.", -1);
    List<Match> expected = new ArrayList<>();
    for (int i = 0; i <= n.subdomainLabels().size(); i++) {
      expected.addAll(oracle(V0, labels[i], i));
      assertCandidatesInclude(V0_INDEX.containment(), labels[i], oracle(V0, labels[i], i));
    }
    List<Match> actual = V0_INDEX.match(n);
    assertEquals(new HashSet<>(expected), new HashSet<>(actual), raw);
    assertEquals(expected.size(), actual.size(), "duplicate matches in " + raw);
    Statistics.label("has a match")
        .collect(!expected.isEmpty())
        .coverage(c -> c.check(true).percentage(p -> p > 50));
  }

  /** Two letters only, so that brands overlap, nest and repeat all the time. */
  @Property
  void matchesOfDenseBrandSetsEqualTheOracle(
      @ForAll("denseBrands") Set<String> brands,
      @ForAll("denseLabel") String label,
      @ForAll long base) {
    Watchlist w = TestWatchlists.of(List.copyOf(brands));
    ContainmentIndex index = ContainmentIndex.build(w, base | 1);
    List<Match> actual = new ArrayList<>();
    index.find(
        label.getBytes(StandardCharsets.US_ASCII),
        3,
        (brand, i, start, end, type, distance) ->
            actual.add(new Match(brand, i, start, end, type, distance)));
    List<Match> expected = oracle(w, label, 3);
    assertEquals(new HashSet<>(expected), new HashSet<>(actual));
    assertEquals(expected.size(), actual.size(), "duplicate matches");
    assertCandidatesInclude(index, label, expected);
  }

  private static List<Match> oracle(Watchlist w, String label, int labelIndex) {
    List<Match> found = new ArrayList<>();
    for (Brand b : w.brands()) {
      for (int at = label.indexOf(b.label()); at >= 0; at = label.indexOf(b.label(), at + 1)) {
        found.add(new Match(b.id(), labelIndex, at, at + b.label().length(), MatchType.EXACT, 0));
      }
    }
    return found;
  }

  /** I1: verification only removes candidates, it never has to add one. */
  private static void assertCandidatesInclude(
      ContainmentIndex index, String label, List<Match> matches) {
    Set<List<Integer>> candidates = new HashSet<>();
    index.candidates(
        label.getBytes(StandardCharsets.US_ASCII),
        c ->
            candidates.add(
                List.of(ContainmentIndex.candidateBrand(c), ContainmentIndex.candidateStart(c))));
    for (Match m : matches) {
      assertTrue(candidates.contains(List.of(m.brandId(), m.start())), m + " in " + label);
    }
  }

  @Provide
  Arbitrary<String> names() {
    Arbitrary<String> brand = Arbitraries.of(V0.brands().stream().map(Brand::label).toList());
    Arbitrary<String> lookalike =
        brand.map(b -> b.replace('a', '\u0430').replace('e', '\u00e9').replace('o', '\u00f8'));
    Arbitrary<String> keyword =
        Arbitraries.of(
            "login", "secure", "verify", "account", "support", "www", "my", "id", "24", "update");
    Arbitrary<String> noise =
        Arbitraries.strings().withCharRange('a', 'z').withCharRange('0', '9').ofMaxLength(6);
    Arbitrary<String> cut = brand.map(b -> b.substring(0, b.length() - 1));
    Arbitrary<String> label =
        Combinators.combine(
                Arbitraries.oneOf(brand, brand, lookalike, keyword, noise, cut)
                    .list()
                    .ofMinSize(1)
                    .ofMaxSize(3),
                Arbitraries.of("", "-", "--"))
            .as((parts, separator) -> String.join(separator, parts));
    return Combinators.combine(
            label.list().ofMinSize(1).ofMaxSize(4),
            Arbitraries.of("com", "net", "co.uk", "github.io", "xyz"))
        .as((labels, suffix) -> String.join(".", labels) + "." + suffix);
  }

  @Provide
  Arbitrary<Set<String>> denseBrands() {
    return Arbitraries.strings()
        .withChars('a', 'b')
        .ofMinLength(1)
        .ofMaxLength(8)
        .set()
        .ofMaxSize(40);
  }

  @Provide
  Arbitrary<String> denseLabel() {
    return Arbitraries.strings().withChars('a', 'b').ofMaxLength(63);
  }

  private static Watchlist withoutTranco(Watchlist w) {
    return new Watchlist(w.brands(), w.trancoListId(), w.trancoFileSha256(), new long[0]);
  }
}
