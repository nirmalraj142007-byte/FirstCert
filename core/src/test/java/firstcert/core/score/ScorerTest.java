package firstcert.core.score;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.match.TestWatchlists;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.ScorerConfigException.Reason;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Expected scores are worked out by hand from the weights in config/scorer-v1.json. What tuning may
 * change is set here, so that these tests hold for every result of tuning.
 */
class ScorerTest {
  private static final Path CONFIG = Path.of("../config/scorer-v1.json");

  private final Normalizer normalizer = new Normalizer();
  private final BrandIndex index = index();
  private final Scorer scorer = new Scorer(untuned(), index.watchlist());

  private static ScorerConfig untuned() {
    return ScorerConfig.load(CONFIG).withTuning(RankWeight.V0, Map.of(), Set.of(), 6, 0.1);
  }

  /** Ranks whose weight is a simple number: 91 gives 1/2, 991 1/3, 9,991 1/4, 99,991 1/5. */
  private static BrandIndex index() {
    TrancoList list = TestWatchlists.list("paypal.com");
    return BrandIndex.build(
        new Watchlist(
            List.of(
                new Brand(0, "paypal", 91, 100),
                new Brand(1, "asana", 991, 1_000),
                new Brand(2, "wellsfargo", 9_991, 10_000),
                new Brand(3, "office", 91, 100),
                new Brand(4, "service-now", 99_991, 200_000),
                new Brand(5, "billings", 991, 1_000)),
            "TEST",
            list.fileSha256()),
        list);
  }

  @Test
  void exactWithKeywordsAndHyphens() {
    // 1.0 * 1/2 + 0.3 (once, for two keywords) + 2 * 0.05
    assertScores("paypal-secure-login.com", MatchType.EXACT, "0.900");
  }

  @Test
  void aBrandInsideAnotherWordScoresLess() {
    // 1.0 * 1/3 * 0.6
    assertScores("wasanaperera.com", MatchType.EXACT, "0.200");
    // The same without a letter next to it: 1.0 * 1/3.
    assertScores("asana24.com", MatchType.EXACT, "0.333");
    // One side is enough: 1.0 * 1/3 * 0.6 + 0.05
    assertScores("my-asanas.com", MatchType.EXACT, "0.250");
  }

  @Test
  void aBrandInASubdomainOrUnderAnotherSuffix() {
    // 0.8 * 1/2
    assertScores("paypal.example.com", MatchType.EXACT, "0.400");
    assertScores("paypal.net", MatchType.EXACT, "0.400");
  }

  @Test
  void typosByTheirDistance() {
    // 0.9 * 1/2 + 0.3 + 0.05
    assertScores("paypa1-login.com", MatchType.TYPO, "0.800");
    // 0.6 * 1/4
    assertScores("welsfarg.com", MatchType.TYPO, "0.150");
  }

  @Test
  void approxInsideALongerWord() {
    // 0.75 * 1/2 * 0.6
    assertScores("mypyapalshop.com", MatchType.APPROX, "0.225");
    // The digit ends a word, so there is a keyword after it: 0.3 more.
    assertScores("mypaypa1secure.com", MatchType.APPROX, "0.525");
    // The match ends at the digit: 0.75 * 1/2
    assertScores("paypa124.com", MatchType.APPROX, "0.375");
  }

  @Test
  void theMatchedBrandIsNotItsOwnKeyword() {
    // 1.0 * 1/2 + 0.05
    assertScores("office-files.com", MatchType.EXACT, "0.550");
    assertScores("office-login.com", MatchType.EXACT, "0.850");
    // For another brand it is one: paypal gets 0.3 more, office does not.
    NormalizedName both = name("paypal-office.com");
    assertArrayEquals(new double[] {0.85, 0.55}, scorer.scores(both, index.match(both)), 1e-9);
    // A keyword that is a part of the match: 1.0 * 1/5 + 2 * 0.05
    assertScores("service-now-x.com", MatchType.EXACT, "0.300");
    // Or that is the misspelt brand: 0.9 * 1/3 + 0.05
    assertScores("billing-x.com", MatchType.TYPO, "0.350");
  }

  @Test
  void aKeywordThatTouchesTheMatchEndsTheWordAndCounts() {
    // 1.0 * 1/2 + 0.3, after and before the brand, on both sides, and with more text behind it
    assertScores("paypalsupport.com", MatchType.EXACT, "0.800");
    assertScores("securepaypal.com", MatchType.EXACT, "0.800");
    assertScores("securepaypallogin.com", MatchType.EXACT, "0.800");
    assertScores("paypalsupportnumberteam2.com", MatchType.EXACT, "0.800");
    // 0.75 * 1/2 + 0.3
    assertScores("paypa1secure.com", MatchType.APPROX, "0.675");
    // In a subdomain: 0.8 * 1/2 + 0.3
    assertScores("paypalsupport.example.com", MatchType.EXACT, "0.700");
  }

  @Test
  void aTouchingKeywordEndsTheWordOnItsOwnSideOnly() {
    // A letter on the other side: 1.0 * 1/2 * 0.6 + 0.3
    assertScores("xpaypalsupport.com", MatchType.EXACT, "0.600");
    // Neither touches the brand: 1.0 * 1/2 * 0.6
    assertScores("paypalxsupport.com", MatchType.EXACT, "0.300");
    // No keyword at all, and the brand itself is none: 1.0 * 1/3 * 0.6 and 1.0 * 1/2 * 0.6
    assertScores("wasanaperera.com", MatchType.EXACT, "0.200");
    NormalizedName twice = name("officeoffice.com");
    assertArrayEquals(new double[] {0.3, 0.3}, scorer.scores(twice, index.match(twice)), 1e-9);
  }

  @Test
  void hyphensCountUpToThree() {
    // 1.0 * 1/2 + 3 * 0.05, with hyphens in a subdomain too
    assertScores("a-b-c.d-paypal-x.com", MatchType.EXACT, "0.650");
  }

  @Test
  void aNameHasTheScoreOfItsBestMatch() {
    NormalizedName n = name("asana.paypal-x.com");
    List<Match> matches = index.match(n);
    // paypal 1.0 * 1/2 + 0.05, then asana in a subdomain 0.8 * 1/3 + 0.05
    assertArrayEquals(new double[] {0.55, 0.3167}, scorer.scores(n, matches), 1e-4);
    assertEquals(0.55, scorer.score(n, matches), 1e-9);
    assertEquals(0, scorer.score(n, List.of()));
  }

  @Test
  void onlyTheSuppressedClassesOfABrandScoreNothing() {
    Map<MatchClass, String> names =
        Map.of(
            MatchClass.EXACT_WORD, "asana-x.com",
            MatchClass.EXACT_INSIDE, "wasanaperera.com",
            MatchClass.TYPO, "asena.com");
    for (MatchClass suppressed : MatchClass.values()) {
      Scorer tuned = tuned(Map.of("asana", Set.of(suppressed)), Set.of(), 6);
      names.forEach((c, raw) -> {
        NormalizedName n = name(raw);
        List<Match> matches = index.match(n);
        assertEquals(c, tuned.matchClass(n, matches.getFirst()), raw);
        double expected = c == suppressed ? 0 : scorer.score(n, matches);
        assertEquals(expected, tuned.score(n, matches), raw + " without " + suppressed);
      });
      // Another brand is not touched.
      NormalizedName other = name("paypal-x.com");
      assertEquals(0.55, tuned.score(other, index.match(other)), 1e-9);
    }
  }

  @Test
  void aTouchingKeywordMakesItAWholeWord() {
    Map<String, MatchClass> expected =
        Map.of(
            "paypal24.com", MatchClass.EXACT_WORD,
            "paypal.example.com", MatchClass.EXACT_WORD,
            "securepaypallogin.com", MatchClass.EXACT_WORD,
            "xpaypalsupport.com", MatchClass.EXACT_INSIDE,
            "mypyapalshop.com", MatchClass.APPROX,
            "paypa1secure.com", MatchClass.APPROX);
    expected.forEach((raw, c) -> {
      NormalizedName n = name(raw);
      assertEquals(c, scorer.matchClass(n, index.match(n).getFirst()), raw);
    });
  }

  @Test
  void theThreeRankWeights() {
    Brand first = new Brand(0, "a", 1, 100);
    Brand hundred = new Brand(0, "a", 100, 1_000);
    Brand tenThousand = new Brand(0, "a", 10_000, 10_000);
    Brand last = new Brand(0, "a", 200_000, 200_000);
    Map<RankWeight, double[]> expected =
        Map.of(
            RankWeight.V0, new double[] {1, 0.4908, 0.25, 0.1886},
            RankWeight.V1, new double[] {1, 0.8, 0.6, 0.5},
            RankWeight.V2, new double[] {1, 0.9, 0.8, 0.6});
    expected.forEach((w, weights) -> {
      double[] actual =
          List.of(first, hundred, tenThousand, last).stream()
              .mapToDouble(b -> w.of(b, 9))
              .toArray();
      assertArrayEquals(weights, actual, 1e-4, w.name());
    });
    // 1.0 * (1 - 0.1 * log10(91)) + 0.05, and 1.0 * 1.0 + 0.05
    NormalizedName n = name("paypal-x.com");
    ScorerConfig c = untuned();
    ScorerConfig v1 = c.withTuning(RankWeight.V1, Map.of(), Set.of(), 6, 0.1);
    ScorerConfig v2 = c.withTuning(RankWeight.V2, Map.of(), Set.of(), 6, 0.1);
    assertEquals(0.8541, new Scorer(v1, index.watchlist()).score(n, index.match(n)), 1e-4);
    assertEquals(1.05, new Scorer(v2, index.watchlist()).score(n, index.match(n)), 1e-9);
    assertNotEquals(v1.sha256(), v2.sha256());
  }

  @Test
  void ordinaryWordsScoreNothingAsTypoOrApprox() {
    Scorer tuned = tuned(Map.of(), Set.of("paypa1", "paypal", "ypaypa"), 6);
    for (String ignored : List.of("paypa1-login.com", "paypa1secure.com")) {
      NormalizedName n = name(ignored);
      assertEquals(1, index.match(n).size());
      assertEquals(0, tuned.score(n, index.match(n)), ignored);
    }
    // Only this very text, and never an EXACT match.
    NormalizedName other = name("paypa2-login.com");
    assertEquals(0.8, tuned.score(other, index.match(other)), 1e-9);
    NormalizedName exact = name("paypal-x.com");
    assertEquals(0.55, tuned.score(exact, index.match(exact)), 1e-9);
  }

  @Test
  void shortBrandsScoreNothingAsApprox() {
    Scorer tuned = tuned(Map.of(), Set.of(), 7);
    NormalizedName approx = name("paypa1secure.com");
    assertEquals(0, tuned.score(approx, index.match(approx)));
    NormalizedName typo = name("paypa1-login.com");
    assertEquals(0.8, tuned.score(typo, index.match(typo)), 1e-9);
  }

  private Scorer tuned(
      Map<String, Set<MatchClass>> suppressed, Set<String> ordinaryWords, int approxMin) {
    return new Scorer(
        untuned().withTuning(RankWeight.V0, suppressed, ordinaryWords, approxMin, 0.1),
        index.watchlist());
  }

  @Test
  void theConfigIsReadWithItsWordListsAndAllFilesAreInTheHash(@TempDir Path dir)
      throws IOException {
    ScorerConfig committed = ScorerConfig.load(CONFIG);
    assertEquals(20, committed.keywords().size());

    Path json = dir.resolve("scorer.json");
    Path words = dir.resolve("keywords.txt");
    String good = Files.readString(CONFIG);
    Files.writeString(json, good);
    Path stopwords = dir.resolve("stopwords-v2.txt");
    Path ordinaryWords = dir.resolve("ordinary-words-v2.txt");
    for (Path file : List.of(words, stopwords, ordinaryWords)) {
      Files.copy(CONFIG.resolveSibling(file.getFileName()), file);
    }
    assertEquals(committed, ScorerConfig.load(json));
    for (Path file : List.of(stopwords, ordinaryWords)) {
      String before = Files.readString(file);
      Files.writeString(file, before + (file.equals(stopwords) ? "zz-9 TYPO\n" : "zz-9\n"));
      assertNotEquals(committed.sha256(), ScorerConfig.load(json).sha256());
      Files.writeString(file, before);
    }
    Files.writeString(words, "login\n\nverify\n");
    ScorerConfig fewer = ScorerConfig.load(json);
    assertEquals(2, fewer.keywords().size());
    assertNotEquals(committed.sha256(), fewer.sha256());
    Files.writeString(json, good.replace("0.75", "0.7"));
    assertNotEquals(fewer.sha256(), ScorerConfig.load(json).sha256());

    for (String bad :
        List.of(
            "{",
            "[]",
            good.replace("0.75", "\"x\""),
            good.replace("0.75", "-1"),
            good.replace("TYPO_D1", "TYPO"),
            good.replace("\"rankOffset\": 9", "\"rankOffset\": 0"),
            good.replace("\"maxHyphens\": 3", "\"maxHyphens\": 2.5"),
            good.replaceFirst("\"V[0-2]\"", "\"V3\""),
            good.replace("stopwordsFile", "stopwords"),
            good.replace("approxMinBrandLength", "approxMin"),
            good.replace("keywordsFile", "keywords"))) {
      Files.writeString(json, bad);
      assertEquals(Reason.MALFORMED_CONFIG, reason(json), bad);
    }
    Files.writeString(json, good);
    for (String bad : List.of("asana\n", "asana EXACT\n", "Asana TYPO\n")) {
      Files.writeString(stopwords, bad);
      assertEquals(Reason.MALFORMED_KEYWORDS, reason(json), bad);
    }
    Files.writeString(stopwords, "asana TYPO\nasana APPROX\n");
    assertEquals(
        Map.of("asana", Set.of(MatchClass.TYPO, MatchClass.APPROX)),
        ScorerConfig.load(json).suppressed());
    Files.writeString(words, "sign in\n");
    assertEquals(Reason.MALFORMED_KEYWORDS, reason(json));
  }

  private static Reason reason(Path json) {
    return assertThrows(ScorerConfigException.class, () -> ScorerConfig.load(json)).reason();
  }

  /** Checks the only match of a name, to three decimals. */
  private void assertScores(String raw, MatchType type, String expected) {
    NormalizedName n = name(raw);
    List<Match> matches = index.match(n);
    assertEquals(1, matches.size(), raw + ": " + matches);
    assertEquals(type, matches.getFirst().type(), raw);
    assertEquals(expected, String.format(Locale.ROOT, "%.3f", scorer.scores(n, matches)[0]), raw);
  }

  private NormalizedName name(String raw) {
    return assertInstanceOf(Normalized.class, normalizer.normalize(raw), raw).name();
  }
}
