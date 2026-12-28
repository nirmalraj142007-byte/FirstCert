package firstcert.core.match;

import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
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

  /** One typing error; positions wrap around, so that it applies to every string. */
  record Edit(int kind, int position, char character) {
    static String applyAll(List<Edit> edits, String s) {
      for (Edit e : edits) {
        s = e.apply(s);
      }
      return s;
    }

    private String apply(String s) {
      if (kind == 0) {
        int at = position % (s.length() + 1);
        return s.substring(0, at) + character + s.substring(at);
      }
      if (s.length() < 2) {
        return s;
      }
      int at = position % s.length();
      String before = s.substring(0, at);
      String after = s.substring(at + 1);
      if (kind == 1) {
        return before + after;
      }
      if (kind == 2 || after.isEmpty()) {
        return before + character + after;
      }
      return before + after.charAt(0) + s.charAt(at) + after.substring(1);
    }
  }

  static Arbitrary<Edit> edit(Arbitrary<Character> characters) {
    return Combinators.combine(
            Arbitraries.integers().between(0, 3),
            Arbitraries.integers().between(0, 9_999),
            characters)
        .as(Edit::new);
  }

  /** A brand of the list with some typing errors. */
  record Misspelt(int brand, List<Edit> edits, Map<Character, Character> letters) {
    String of(List<String> brands) {
      return withLetters(Edit.applyAll(edits, brands.get(brand % brands.size())), letters);
    }
  }

  /**
   * Watchlists of 20 to 200 brands, many of them one or two edits apart, with a name whose
   * registrable label is made of misspelt brands and other text.
   */
  public static Arbitrary<Case> typoCases() {
    // Few letters, so that brands and their errors resemble each other; often a length at which
    // the number of allowed edits or the token limit changes.
    Arbitrary<Character> characters =
        Arbitraries.frequencyOf(
            Tuple.of(6, Arbitraries.chars().range('a', 'e')),
            Tuple.of(1, Arbitraries.chars().range('a', 'z')),
            Tuple.of(1, Arbitraries.of('0', '1', '-')));
    Arbitrary<Integer> length =
        Arbitraries.oneOf(
            Arbitraries.of(MIN_BRAND, 8, 9, 10, 11, 23, MAX_BRAND),
            Arbitraries.integers().between(MIN_BRAND, MAX_BRAND));
    Arbitrary<List<String>> words =
        length
            .flatMap(n -> characters.list().ofSize(n))
            .map(cs -> cs.stream().map(String::valueOf).collect(Collectors.joining()))
            .list()
            .ofMinSize(20)
            .ofMaxSize(100)
            .uniqueElements();
    Arbitrary<Map<Character, Character>> letters =
        Arbitraries.of(List.of(Map.of(), Map.of(), Map.of(), CYRILLIC, ACCENTED));
    Arbitrary<Misspelt> misspelt =
        Combinators.combine(
                Arbitraries.integers().between(0, 9_999),
                edit(characters).list().ofMaxSize(3),
                letters)
            .as(Misspelt::new);
    Arbitrary<String> other = Arbitraries.of("login", "secure", "my", "24", "account", "");
    Arbitrary<List<Object>> pieces =
        Arbitraries.frequencyOf(
                Tuple.of(3, misspelt.map(m -> (Object) m)), Tuple.of(1, other.map(o -> (Object) o)))
            .list()
            .ofMinSize(1)
            .ofMaxSize(3);
    Arbitrary<String> separator = Arbitraries.of("-", "-", "-", "");
    Arbitrary<String> subdomain = Arbitraries.of("", "", "www.", "login.");
    return Combinators.combine(words, misspelt.list().ofMaxSize(100), pieces, separator, subdomain)
        .as((w, similar, p, s, sub) -> {
          Set<String> brands = new LinkedHashSet<>(w);
          for (Misspelt m : similar) {
            String b = Edit.applyAll(m.edits(), w.get(m.brand() % w.size()));
            if (b.length() >= MIN_BRAND && b.length() <= MAX_BRAND) {
              brands.add(b);
            }
          }
          List<String> all = List.copyOf(brands);
          String label =
              p.stream()
                  .map(x -> x instanceof Misspelt m ? m.of(all) : x.toString())
                  .collect(Collectors.joining(s));
          return new Case(all, sub + hostLabel(label) + ".com", false);
        });
  }

  /** Longest labels of {@link #approxCases}, so that the names stay below the probe cap. */
  private static final int MAX_APPROX_LABEL = 36;

  private static final int MAX_APPROX_SUBDOMAIN = 18;

  /**
   * A brand with an edit between other text. The edit is at the first or last character, or
   * anywhere.
   */
  record Hidden(
      String before,
      int brand,
      int edits,
      int place,
      Edit edit,
      Edit second,
      String after,
      Map<Character, Character> letters) {
    String of(List<String> brands) {
      String b = brands.get(brand % brands.size());
      int position =
          switch (place) {
            case 0 -> 0;
            case 1 -> b.length() - 1;
            default -> edit.position();
          };
      if (edits > 0) {
        b = new Edit(edit.kind(), position, edit.character()).apply(b);
      }
      if (edits > 1) {
        b = second.apply(b);
      }
      return withLetters(before + b + after, letters);
    }
  }

  /**
   * Watchlists of 10 to 60 brands of up to three lengths, with a name in whose labels brands with
   * mostly one edit are surrounded by other text, or are at the start or end of the label.
   */
  public static Arbitrary<Case> approxCases() {
    Arbitrary<Character> characters =
        Arbitraries.frequencyOf(
            Tuple.of(8, Arbitraries.chars().range('a', 'f')),
            Tuple.of(2, Arbitraries.chars().range('a', 'z')),
            Tuple.of(1, Arbitraries.of('0', '1', '-')));
    Arbitrary<Integer> length =
        Arbitraries.oneOf(
            Arbitraries.of(MIN_BRAND, 6, 7, 9, 10, 23, MAX_BRAND),
            Arbitraries.integers().between(6, 12));
    Arbitrary<List<String>> words =
        length
            .set()
            .ofMinSize(1)
            .ofMaxSize(3)
            .flatMap(ls ->
                Arbitraries.of(ls)
                    .flatMap(n -> characters.list().ofSize(n))
                    .map(cs -> cs.stream().map(String::valueOf).collect(Collectors.joining()))
                    .list()
                    .ofMinSize(10)
                    .ofMaxSize(30)
                    .uniqueElements());
    // Substitutions and swaps only, so that there are no more lengths.
    Arbitrary<Edit> sameLength =
        Combinators.combine(
                Arbitraries.of(2, 3), Arbitraries.integers().between(0, 9_999), characters)
            .as(Edit::new);
    Arbitrary<Misspelt> similar =
        Combinators.combine(Arbitraries.integers().between(0, 9_999), sameLength.list().ofSize(1))
            .as((b, e) -> new Misspelt(b, e, Map.of()));
    Arbitrary<String> noise =
        Arbitraries.oneOf(
            Arbitraries.just(""),
            Arbitraries.of("-", "my-", "login", "1", "x"),
            characters
                .list()
                .ofMinSize(1)
                .ofMaxSize(6)
                .map(cs -> cs.stream().map(String::valueOf).collect(Collectors.joining())));
    Arbitrary<Map<Character, Character>> letters =
        Arbitraries.of(List.of(Map.of(), Map.of(), Map.of(), CYRILLIC, ACCENTED));
    Arbitrary<Hidden> hidden =
        Combinators.combine(
                noise,
                Arbitraries.integers().between(0, 9_999),
                Arbitraries.frequency(Tuple.of(1, 0), Tuple.of(8, 1), Tuple.of(1, 2)),
                Arbitraries.integers().between(0, 3),
                edit(characters),
                edit(characters),
                noise,
                letters)
            .as(Hidden::new);
    return Combinators.combine(
            words,
            similar.list().ofMaxSize(30),
            hidden.list().ofMinSize(1).ofMaxSize(2),
            hidden.optional(0.4))
        .as((w, more, registrable, subdomain) -> {
          Set<String> brands = new LinkedHashSet<>(w);
          more.forEach(m -> brands.add(m.of(w)));
          List<String> all = List.copyOf(brands);
          String label = registrable.stream().map(h -> h.of(all)).collect(Collectors.joining());
          String name = shortLabel(label, MAX_APPROX_LABEL) + ".com";
          if (subdomain.isPresent()) {
            name = shortLabel(subdomain.get().of(all), MAX_APPROX_SUBDOMAIN) + "." + name;
          }
          return new Case(all, name, false);
        });
  }

  private static String shortLabel(String raw, int most) {
    return hostLabel(
        raw.replaceAll("^-+", "").transform(s -> s.substring(0, Math.min(most, s.length()))));
  }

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

  static Case toCase(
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
        if (!name.equals(suffix)) {
          break; // over 253 characters, possibly only as punycode
        }
        longer = "x." + suffix; // the label and the suffix are a public suffix, such as hu.net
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
      return withLetters(s, letters);
    }
  }

  private static String withLetters(String s, Map<Character, Character> letters) {
    StringBuilder out = new StringBuilder();
    s.chars().forEach(c -> out.append(letters.getOrDefault((char) c, (char) c)));
    return out.toString();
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
