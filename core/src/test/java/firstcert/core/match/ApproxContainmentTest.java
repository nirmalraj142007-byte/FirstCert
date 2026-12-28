package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.oracle.BruteForceOracle;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import firstcert.ct.CertNames;
import firstcert.ct.FileTileSource;
import firstcert.ct.LogEntry;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class ApproxContainmentTest {
  private static final int PAYPAL = 0;
  private static final int AMAZON = 1;
  private static final int APPLE = 2;
  private static final int LONGEST = 3;
  private static final String LONGEST_LABEL = "abcdefghijklmnopqrstuvwx";
  private static final List<String> BRANDS = List.of("paypal", "amazon", "apple", LONGEST_LABEL);

  private final Normalizer normalizer = new Normalizer();
  private final BrandIndex index = TestWatchlists.index(BRANDS, "paypal.com");

  @Test
  void aMisspeltBrandInsideALongerWord() {
    assertEquals(List.of(approx(PAYPAL, 0, 0, 6)), match("paypa1secure-login.com"));
    assertEquals(List.of(approx(PAYPAL, 0, 2, 8)), match("mypaypa1secure.com")); // substitution
    assertEquals(List.of(approx(PAYPAL, 0, 2, 8)), match("mypyapalsecure.com")); // swap
    assertEquals(List.of(approx(PAYPAL, 0, 2, 9)), match("mypay-palsecure.com")); // insertion
    // A missing letter: with the next letter, the part is as long as the brand.
    assertEquals(List.of(approx(PAYPAL, 0, 2, 8)), match("mypaypasecure.com"));
  }

  /** A whole token is a TYPO already in the registrable label; other labels have only APPROX. */
  @Test
  void aBrandThatIsATypoInTheLabelIsNotApproxThere() {
    assertEquals(
        List.of(new Match(PAYPAL, 0, 0, 6, MatchType.TYPO, 1)), match("paypa1-secure-login.com"));
    assertEquals(List.of(approx(PAYPAL, 0, 0, 6)), match("paypa1-secure.example.com"));
    // Per label: a typo in one does not hide the brand in another.
    assertEquals(
        List.of(new Match(PAYPAL, 1, 0, 6, MatchType.TYPO, 1), approx(PAYPAL, 0, 2, 8)),
        match("mypaypa1x.paypa1.com"));
  }

  /** The windows next to an exact match are one edit from the brand too. */
  @Test
  void aBrandThatIsExactInTheLabelIsNotApproxThere() {
    assertEquals(
        List.of(new Match(AMAZON, 0, 1, 7, MatchType.EXACT, 0)), match("xamazonsupport.com"));
    assertEquals(
        List.of(new Match(AMAZON, 0, 11, 17, MatchType.EXACT, 0)), match("xamaz0nxyz-amazon.com"));
  }

  @Test
  void aBrandWithoutItsLastLetterAtTheEndOrItsFirstAtTheStart() {
    assertEquals(List.of(approx(PAYPAL, 0, 2, 7)), match("mypaypa.com"));
    assertEquals(List.of(approx(PAYPAL, 0, 0, 5)), match("aypalsecure.com"));
  }

  @Test
  void theWindowAsLongAsTheBrandIsPreferredThenTheLongerThenTheLeftmost() {
    // The longer window comes first in the label, then the one of the brand's length.
    assertEquals(List.of(approx(PAYPAL, 0, 10, 16)), match("xpay-palxxpaypa1x.com"));
    // "aypal" is left of "pay-pal", but one letter short.
    assertEquals(List.of(approx(PAYPAL, 0, 6, 13)), match("aypalxpay-palx.com"));
    assertEquals(List.of(approx(PAYPAL, 0, 1, 7)), match("xpaypa1xxpaypa2x.com"));
  }

  @Test
  void onlyBrandsOfSixToTwentyFourCharactersAndOnlyOneEdit() {
    assertEquals(List.of(), match("myapp1ex.com"));
    assertTrue(BRANDS.get(APPLE).length() == 5);
    assertEquals(
        List.of(approx(LONGEST, 0, 1, 26)),
        match("1" + LONGEST_LABEL.replace("m", "m-") + "1.com"));
    assertEquals(List.of(), match("mypyapa1secure.com"));
  }

  @Test
  void eachLabelIsSearchedAndNoTrancoDomain() {
    assertEquals(
        List.of(approx(PAYPAL, 1, 2, 8), approx(PAYPAL, 0, 0, 6)), match("paypa1x.mypaypa1x.com"));
    assertEquals(List.of(), match("mypaypa1x.paypal.com"));
    // A whole label is no part of a longer one, but its first letters are.
    assertEquals(List.of(approx(PAYPAL, 0, 0, 5)), match("paypa1.example.com"));
  }

  /** Every length from 5 to 24, so that every window is looked up. */
  private static List<String> allLengths() {
    List<String> brands = new ArrayList<>(List.of("paypal"));
    for (int length = 5; length <= 24; length++) {
      brands.add("z".repeat(length));
    }
    return brands;
  }

  @Test
  void labelsOfTwelveAndTwentyCharactersStayFarBelowTheCap() {
    DeleteKeyIndex d = TestWatchlists.index(allLengths()).deleteKeys();
    for (String label : List.of("paypa1secure", "secure-paypa1account")) {
      ProbeBudget budget = new ProbeBudget(BrandIndex.MAX_PROBES);
      List<Integer> found = new ArrayList<>();
      d.findApprox(ascii(label), 0, (brand, l, s, e, type, k) -> found.add(brand), budget);
      assertEquals(List.of(PAYPAL), found);
      long probes = BrandIndex.MAX_PROBES - budget.remaining();
      assertEquals(distinctProbes(label), probes, label);
      assertTrue(probes < (label.length() == 12 ? 300 : 1_500), label + ": " + probes);
    }
  }

  /** The strings that must be looked up, collected without any shortcut. */
  private static int distinctProbes(String label) {
    Set<String> strings = new HashSet<>();
    for (int w = 5; w <= 25 && w < label.length(); w++) {
      for (int s = 0; s + w <= label.length(); s++) {
        String window = label.substring(s, s + w);
        if (w < 24) {
          strings.add(window);
        }
        for (int i = 0; w > 5 && i < w; i++) {
          strings.add(window.substring(0, i) + window.substring(i + 1));
        }
      }
    }
    return strings.size();
  }

  /** A long label uses up the probes, but what follows a hyphen or digit is searched first. */
  @Test
  void aCappedLabelIsSearchedAfterHyphensAndDigitsFirst() {
    BrandIndex wide = TestWatchlists.index(allLengths());
    String filler = "qwertyuioasdfghjklxcvbnmqwrtyuiosdfghj";
    assertEquals(
        List.of(approx(PAYPAL, 0, 39, 45)), wide.match(name(filler + "-paypa1secure.com")));
    assertEquals(1, wide.probeOverflows());
    assertEquals(List.of(), wide.match(name(filler + "xpaypa1secure.com")));
    assertEquals(2, wide.probeOverflows());
  }

  /** All that a capped search reports is right, and nothing of the other kinds is lost. */
  @Test
  void aCappedNameGivesPartOfTheOracleMatches() {
    BrandIndex wide = TestWatchlists.index(allLengths());
    BruteForceOracle oracle = new BruteForceOracle(wide::isTrancoDomain);
    String filler = "qwertyuioasdfghjklxcvbnmqwrtyuiosdfghjkzxcvb";
    for (String raw :
        List.of(
            "paypal-x." + filler + "-pay-pal.paypa1x" + filler + ".com",
            "paypal." + filler + "." + filler + "-paypa1.com")) {
      long before = wide.probeOverflows();
      Set<Match> expected =
          new HashSet<>(oracle.match(name(raw), wide.watchlist(), Set.of(MatchType.values())));
      List<Match> actual = wide.match(name(raw));
      assertEquals(before + 1, wide.probeOverflows(), raw);
      assertTrue(expected.containsAll(actual), raw);
      expected.removeIf(m -> m.type() == MatchType.APPROX);
      assertTrue(actual.containsAll(expected), raw);
    }
  }

  /** Real names against the 1,000 best-known brands. */
  @Test
  void fixtureNamesEqualTheOracle() throws IOException {
    Watchlist v0 = TestWatchlists.v0();
    List<Brand> best = v0.brands().subList(0, 1_000);
    Watchlist w = new Watchlist(best, v0.trancoListId(), v0.trancoFileSha256());
    TrancoList list = TestWatchlists.v0List();
    BrandIndex real = BrandIndex.build(w, list);
    BruteForceOracle oracle = new BruteForceOracle(real::isTrancoDomain);
    List<NormalizedName> names =
        fixtureNames().stream().filter(n -> !real.isTrancoDomain(n.registrable())).toList();
    List<NormalizedName> sample = new ArrayList<>();
    for (int i = 0; i < names.size(); i += Math.max(1, names.size() / 400)) {
      sample.add(names.get(i));
    }
    long approx =
        sample.parallelStream()
            .mapToLong(n -> {
              long before = real.probeOverflows();
              List<Match> actual = real.match(n);
              Set<Match> expected = new HashSet<>(oracle.match(n, w, Set.of(MatchType.values())));
              if (real.probeOverflows() == before) {
                assertEquals(expected, new HashSet<>(actual), n.skeleton());
              }
              assertTrue(expected.containsAll(actual), n.skeleton());
              return actual.stream().filter(m -> m.type() == MatchType.APPROX).count();
            })
            .sum();
    assertTrue(approx > 5, "only " + approx + " approximate matches");
  }

  private List<NormalizedName> fixtureNames() throws IOException {
    LogInfo log;
    try (InputStream in = Files.newInputStream(Path.of("../data/ct/log_list.json"))) {
      log = LogList.byName(LogList.parse(in), "sycamore2027h1");
    }
    FileTileSource tiles = new FileTileSource(Path.of("../ct/src/test/resources/tiles"));
    Set<String> raw = new TreeSet<>();
    for (long tile = 7_600_365; tile < 7_600_370; tile++) {
      for (LogEntry e : tiles.fetch(log, tile, 256).entries()) {
        raw.addAll(CertNames.extract(e).dnsNames());
      }
    }
    List<NormalizedName> names = new ArrayList<>();
    for (String s : raw) {
      if (normalizer.normalize(s) instanceof Normalized(NormalizedName n)) {
        names.add(n);
      }
    }
    return names;
  }

  private List<Match> match(String raw) {
    return index.match(name(raw));
  }

  private NormalizedName name(String raw) {
    return assertInstanceOf(Normalized.class, normalizer.normalize(raw), raw).name();
  }

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  private static Match approx(int brand, int label, int start, int end) {
    return new Match(brand, label, start, end, MatchType.APPROX, 1);
  }
}
