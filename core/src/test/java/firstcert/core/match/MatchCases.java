package firstcert.core.match;

import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.Tuple;

/** The random watchlists and names on which every matcher is compared with the oracle. */
public final class MatchCases {
  static final int MIN_BRAND = 5;
  static final int MAX_BRAND = 24;
  private static final int MAX_LABEL = 63;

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
  public record Case(List<String> brands, String name, boolean listed) {}

  /** Watchlists of 50 to 500 brands with a certificate name that often contains several. */
  public static Arbitrary<Case> cases() {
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

  private MatchCases() {}
}
