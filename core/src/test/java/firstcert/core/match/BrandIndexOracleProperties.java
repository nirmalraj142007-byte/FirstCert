package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.statistics.StatisticsReport;

/**
 * The index against {@link BruteForceOracle} on random watchlists.
 *
 * <p>I1: every oracle match is among the index candidates. I2: the verified matches of the index
 * are exactly the oracle's.
 */
class BrandIndexOracleProperties {
  private static final int MIN_BRAND = 5;
  private static final int MAX_BRAND = 24;
  private static final int MAX_LABEL = 63;
  private static final Set<MatchType> EXACT = Set.of(MatchType.EXACT);

  /** Cyrillic lookalikes. */
  private static final Map<Character, Character> CYRILLIC =
      Map.of(
          'a', '\u0430', 'c', '\u0441', 'e', '\u0435', 'i', '\u0456', 'o', '\u043e', 'p', '\u0440',
          's', '\u0455', 'x', '\u0445', 'y', '\u0443');

  private static final Map<Character, Character> ACCENTED =
      Map.of(
          'a', '\u00e0', 'c', '\u00e7', 'e', '\u00e9', 'i', '\u00ef', 'l', '\u0142', 'n', '\u00f1',
          'o', '\u00f6', 'u', '\u00fc', 'z', '\u017e');

  private static final Normalizer NORMALIZER = new Normalizer();

  /** The brands, a certificate name, and whether its domain is on the Tranco list. */
  record Case(List<String> brands, String name, boolean listed) {}

  @Property
  @StatisticsReport(StatisticsReport.StatisticsReportMode.OFF)
  void indexEqualsTheOracle(@ForAll("cases") Case c, @ForAll long base, @ForAll long key) {
    NormalizedName n = name(c.name);
    Set<String> listed = c.listed ? Set.of(n.registrable()) : Set.of("listed.example.com");
    TrancoList list = TestWatchlists.list(listed.toArray(String[]::new));
    Watchlist w = TestWatchlists.of(c.brands);
    // Like BrandIndex.build, but with secrets that a failing try can be repeated with.
    BrandIndex index =
        new BrandIndex(w, ContainmentIndex.build(w, base | 1), TrancoFilter.build(list, key, ~key));

    // The oracle gets the plain set, so that the fingerprint lookup is checked too.
    List<Match> expected = new BruteForceOracle(listed::contains).match(n, w, EXACT);
    List<Match> actual = index.match(n);

    assertCandidatesInclude(index, n, expected);
    assertEquals(new HashSet<>(expected), new HashSet<>(actual), "I2");
    assertEquals(expected.size(), actual.size(), "duplicate matches");
    assertEquals(0, index.probeCapOverflows(), "the names must stay below the probe cap");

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
    for (int length = MIN_BRAND; length <= MAX_BRAND; length++) {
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
    assertEquals(1, index.probeCapOverflows());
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
    Arbitrary<List<String>> words = word().list().ofMinSize(50).ofMaxSize(300).uniqueElements();
    Arbitrary<List<Derived>> derived = derived().list().ofMaxSize(200);
    Arbitrary<List<List<Part>>> labels =
        part().list().ofMinSize(1).ofMaxSize(5).list().ofMinSize(1).ofMaxSize(4);
    Arbitrary<String> suffix = Arbitraries.of("com", "net", "co.uk", "github.io", "xyz");
    // One name in ten belongs to a listed domain.
    Arbitrary<Boolean> listed = Arbitraries.integers().between(0, 9).map(i -> i == 9);
    return Combinators.combine(words, derived, labels, suffix, listed)
        .as((w, d, l, s, isListed) -> toCase(w, d, l, s, isListed));
  }

  private static Case toCase(
      List<String> words,
      List<Derived> derived,
      List<List<Part>> labels,
      String suffix,
      boolean listed) {
    Set<String> brands = new LinkedHashSet<>(words);
    for (Derived d : derived) {
      brands.add(d.of(words));
    }
    List<String> all = List.copyOf(brands);
    String name = suffix;
    for (List<Part> parts : labels) {
      StringBuilder label = new StringBuilder();
      parts.forEach(p -> label.append(p.text(words, all)));
      String longer = hostLabel(label.toString()) + "." + name;
      if (!isValid(longer)) {
        break; // over 253 characters, possibly only as punycode
      }
      name = longer;
    }
    return new Case(all, name, listed);
  }

  /** The longest start of {@code raw} that is a valid label, also as punycode; "x" if none is. */
  private static String hostLabel(String raw) {
    String s = raw.replaceAll("^-+", "");
    for (int length = Math.min(MAX_LABEL, s.length()); length > 0; length--) {
      String label = s.substring(0, length);
      if (isValid(label + ".com")) {
        return label;
      }
    }
    return "x";
  }

  private static boolean isValid(String name) {
    return NORMALIZER.normalize(name) instanceof Normalized;
  }

  private static Arbitrary<String> word() {
    Arbitrary<String> letters =
        Arbitraries.strings().withCharRange('a', 'z').ofMinLength(MIN_BRAND).ofMaxLength(MAX_BRAND);
    Arbitrary<String> digitsAndHyphens =
        Arbitraries.strings()
            .withCharRange('a', 'z')
            .numeric()
            .withChars('-')
            .ofMinLength(MIN_BRAND)
            .ofMaxLength(MAX_BRAND);
    Arbitrary<String> repeated =
        Combinators.combine(
                Arbitraries.chars().range('a', 'c'),
                Arbitraries.integers().between(MIN_BRAND, MAX_BRAND))
            .as((c, n) -> String.valueOf(c).repeat(n));
    return Arbitraries.frequencyOf(
        Tuple.of(6, letters), Tuple.of(3, digitsAndHyphens), Tuple.of(1, repeated));
  }

  /** A brand made from the words {@code a} and {@code b}, so that brands nest and overlap. */
  record Derived(boolean inside, int a, int b, int cut) {
    String of(List<String> words) {
      String first = words.get(a % words.size());
      String second = words.get(b % words.size());
      if (inside) {
        int length = MIN_BRAND + cut % (first.length() - MIN_BRAND + 1);
        int start = b % (first.length() - length + 1);
        return first.substring(start, start + length);
      }
      // The end of one word and the start of another: overlaps both where they are adjacent.
      int head = 1 + cut % (MIN_BRAND - 1);
      return first.substring(first.length() - head) + second.substring(0, MIN_BRAND);
    }
  }

  private static Arbitrary<Derived> derived() {
    Arbitrary<Integer> number = Arbitraries.integers().between(0, 9_999);
    return Combinators.combine(Arbitraries.of(true, false), number, number, number)
        .as(Derived::new);
  }

  /** A piece of a label: a brand or other text, possibly written with lookalike letters. */
  record Part(int kind, int brand, String other, Map<Character, Character> letters) {
    String text(List<String> words, List<String> all) {
      String s =
          switch (kind) {
            case 0, 1 -> words.get(brand % words.size());
            // The derived brands are at the end.
            case 2, 3 -> all.get(all.size() - 1 - brand % Math.min(all.size(), 200));
            // Two adjacent words, which derived brands may overlap.
            case 4 -> words.get(brand % words.size()) + words.get((brand + 1) % words.size());
            // Almost a brand.
            case 5 -> words.get(brand % words.size()).substring(1);
            default -> other;
          };
      StringBuilder out = new StringBuilder();
      s.chars().forEach(c -> out.append(letters.getOrDefault((char) c, (char) c)));
      return out.toString();
    }
  }

  private static Arbitrary<Part> part() {
    Arbitrary<String> keyword =
        Arbitraries.of("login", "secure", "verify", "account", "support", "update", "www", "id");
    Arbitrary<String> noise =
        Arbitraries.strings().withCharRange('a', 'z').numeric().withChars('-').ofMaxLength(4);
    Arbitrary<Map<Character, Character>> letters =
        Arbitraries.of(List.of(Map.of(), Map.of(), Map.of(), CYRILLIC, ACCENTED));
    return Combinators.combine(
            Arbitraries.integers().between(0, 9),
            Arbitraries.integers().between(0, 9_999),
            Arbitraries.oneOf(keyword, noise, Arbitraries.just("-")),
            letters)
        .as(Part::new);
  }
}
