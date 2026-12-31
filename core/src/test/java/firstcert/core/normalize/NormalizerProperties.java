package firstcert.core.normalize;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.net.InternetDomainName;
import firstcert.ct.CertNames;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LogEntry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.statistics.StatisticsReport;
import org.junit.jupiter.api.Test;

class NormalizerProperties {
  // Test working directory is the core module.
  private static final Path TILES = Path.of("../ct/src/test/resources/tiles");
  private static final Path SLICE = Path.of("../fixtures/slice");
  private static final int SLICE_TILES = 20;

  private final Normalizer normalizer = new Normalizer();

  @Property
  @StatisticsReport(StatisticsReport.StatisticsReportMode.OFF)
  void idempotent(@ForAll("domainLike") String raw) {
    NormalizeResult first = normalizer.normalize(raw);
    Statistics.label("normalized")
        .collect(first instanceof Normalized)
        .coverage(c -> c.check(true).percentage(p -> p > 20));
    if (first instanceof Normalized(NormalizedName a)) {
      NormalizedName b =
          assertInstanceOf(Normalized.class, normalizer.normalize(a.ascii()), a.ascii()).name();
      // original and wildcard differ by design.
      assertEquals(a.ascii(), b.ascii());
      assertEquals(a.skeleton(), b.skeleton());
      assertEquals(a.registrable(), b.registrable());
      assertEquals(a.registrableLabel(), b.registrableLabel());
      assertEquals(a.subdomainLabels(), b.subdomainLabels());
    }
  }

  @Property
  void pureAsciiSkeletonEqualsAscii(@ForAll("asciiNames") String raw) {
    if (normalizer.normalize(raw) instanceof Normalized(NormalizedName n)) {
      assertEquals(n.ascii(), n.skeleton());
    }
  }

  @Property
  void skeletonHasAsManyLabelsAsAscii(@ForAll("domainLike") String raw) {
    if (normalizer.normalize(raw) instanceof Normalized(NormalizedName n)) {
      assertEquals(
          n.ascii().split("\\.", -1).length, n.skeleton().split("\\.", -1).length, n.skeleton());
    }
  }

  @Provide
  Arbitrary<String> asciiNames() {
    Arbitrary<String> label =
        Arbitraries.strings()
            .withCharRange('a', 'z')
            .withCharRange('A', 'Z')
            .withCharRange('0', '9')
            .withChars('-', '_', 'r', 'n', 'm')
            .ofMinLength(1)
            .ofMaxLength(12)
            .filter(s -> !s.toLowerCase(Locale.ROOT).startsWith("xn--"));
    return names(label);
  }

  @Provide
  Arbitrary<String> domainLike() {
    Arbitrary<String> plain =
        Arbitraries.strings()
            .withCharRange('a', 'z')
            .withCharRange('A', 'Z')
            .withCharRange('0', '9')
            .withChars('-', '_')
            .ofMinLength(1)
            .ofMaxLength(10);
    // Cyrillic, Greek, accented, fullwidth, sharp s, dotted I, CJK, joiners, ideographic stop,
    // and characters whose skeleton contains a dot (U+0660, U+A4F8, U+A4FA).
    Arbitrary<String> unicode =
        Arbitraries.strings()
            .withChars(
                "ab1-\u0430\u0435\u043e\u0440\u03bf\u00e9\u00fc\u00df\u0130\u0131\uff41\u4e2d"
                    .toCharArray())
            .withChars(
                '\u0301', '\u200d', '\u3002', '\u0660', '\u05d0', '\u217f', '\ua4f8', '\ua4fa')
            .ofMinLength(1)
            .ofMaxLength(10);
    Arbitrary<String> ace =
        Arbitraries.strings()
            .withCharRange('a', 'z')
            .withCharRange('0', '9')
            .withChars('-')
            .ofMaxLength(10)
            .map(s -> "xn--" + s);
    Arbitrary<String> realAce =
        Arbitraries.of("xn--pypal-4ve", "xn--strae-oqa", "xn--ls8h", "XN--PYPAL-4VE");
    return names(Arbitraries.oneOf(plain, plain, unicode, ace, realAce));
  }

  private static Arbitrary<String> names(Arbitrary<String> label) {
    Arbitrary<String> suffix =
        Arbitraries.of("com", "de", "co.uk", "blogspot.com", "github.io", "CK", "invalidtld", "");
    return Combinators.combine(
            Arbitraries.of("", "*."),
            label.list().ofMinSize(1).ofMaxSize(4),
            suffix,
            Arbitraries.of("", "."))
        .as((star, labels, tld, dot) -> star + String.join(".", labels) + "." + tld + dot);
  }

  /** Every name in the fixture tiles (and fixtures/slice, if present) agrees with Guava. */
  @Test
  void registrableEqualsGuavaOverFixtureNames() throws IOException {
    List<String> names = fixtureNames();
    assertTrue(names.size() >= 1280, "fixture names: " + names.size());
    names.addAll(sliceNames());
    int normalized = 0;
    for (String raw : names) {
      NormalizeResult result = normalizer.normalize(raw);
      String bare = raw.toLowerCase(Locale.ROOT).replaceFirst("^\\*\\.", "");
      boolean guavaAccepts =
          InternetDomainName.isValid(bare) && InternetDomainName.from(bare).isUnderPublicSuffix();
      if (result instanceof Normalized(NormalizedName n)) {
        normalized++;
        assertEquals(
            InternetDomainName.from(n.ascii()).topPrivateDomain().toString(), n.registrable());
        if (guavaAccepts) {
          assertEquals(
              InternetDomainName.from(bare).topPrivateDomain().toString(), n.registrable(), raw);
        }
      } else {
        assertTrue(!guavaAccepts, "Guava accepts a rejected name: " + raw + " " + result);
      }
    }
    assertTrue(normalized > names.size() * 9 / 10, normalized + " of " + names.size());
  }

  private static List<String> fixtureNames() throws IOException {
    List<String> names = new ArrayList<>();
    for (Path tile : dataTiles(TILES)) {
      addNames(Files.readAllBytes(tile), names);
    }
    return names;
  }

  private static List<Path> dataTiles(Path dir) throws IOException {
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(p -> p.toString().contains("/tile/data/"))
          .filter(p -> !p.toString().endsWith(".tmp"))
          .filter(Files::isRegularFile)
          .sorted()
          .toList();
    }
  }

  private static void addNames(byte[] tile, List<String> names) {
    for (LogEntry e : LeafDecoder.decode(tile, 0).entries()) {
      CertNames c = CertNames.extract(e);
      names.addAll(c.dnsNames());
      c.commonName().ifPresent(names::add);
    }
  }

  /** The names in some tiles of fixtures/slice, compressed as {@code fixtures fetch} saves them. */
  private static List<String> sliceNames() throws IOException {
    List<String> names = new ArrayList<>();
    if (Files.isDirectory(SLICE)) {
      List<Path> tiles = dataTiles(SLICE);
      for (int i = 0; i < tiles.size(); i += Math.ceilDiv(tiles.size(), SLICE_TILES)) {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(tiles.get(i)))) {
          addNames(in.readAllBytes(), names);
        }
      }
    }
    return names;
  }
}
