package firstcert.core.score;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.match.TestWatchlists;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.MatchFeatures.Place;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Every weight here is a power of ten or a small number, so that a sum shows its parts. */
class WeightScorerTest {
  private static final String CONFIG =
      """
      {
        "model": "logistic-regression",
        "base": 1000,
        "matchClass": {"EXACT_WORD": 100, "EXACT_INSIDE": 200, "TYPO": 300, "APPROX": 400},
        "place": {"WHOLE": 10, "PART": 20, "SUBDOMAIN": 30},
        "keyword": 5,
        "digits": [0, 0.1, 0.2],
        "hyphens": [0, 0.01, 0.02],
        "labelLength": {"upTo": [6, 9], "weights": [0.001, 0.002, 0.003]},
        "brands": {"paypal": 10000}, "otherBrands": 20000,
        "suffixes": {"shop": 100000, "vercel.app": 200000}, "otherSuffixes": 0,
        "keywordsFile": "keywords.txt",
        "serviceLabelsFile": "services.txt",
        "stopwordsFile": "stopwords.txt",
        "ordinaryWordsFile": "ordinary.txt",
        "approxMinBrandLength": 7,
        "scoreFloor": 0.25
      }
      """;

  private final Normalizer normalizer = new Normalizer();
  private final BrandIndex index = index();
  private final Path json;

  WeightScorerTest(@TempDir Path dir) {
    json = dir.resolve("scorer.json");
  }

  @BeforeEach
  void files() throws IOException {
    Files.writeString(json, CONFIG);
    Files.writeString(json.resolveSibling("keywords.txt"), "login\nmail\n");
    Files.writeString(json.resolveSibling("services.txt"), "www\nmail\nasana\nmta-sts\n");
    Files.writeString(json.resolveSibling("stopwords.txt"), "wellsfargo EXACT_WORD\n");
    Files.writeString(json.resolveSibling("ordinary.txt"), "paypol\n");
  }

  private static BrandIndex index() {
    TrancoList list = TestWatchlists.list("popular.com");
    return BrandIndex.build(
        new Watchlist(
            List.of(
                new Brand(0, "paypal", 91, 100),
                new Brand(1, "asana", 991, 1_000),
                new Brand(2, "wellsfargo", 9_991, 10_000)),
            "TEST",
            list.fileSha256()),
        list);
  }

  private NormalizedName name(String s) {
    return assertInstanceOf(Normalized.class, normalizer.normalize(s)).name();
  }

  private double score(String s) {
    NormalizedName n = name(s);
    return NameScorer.load(json, index.watchlist()).score(n, index.match(n));
  }

  @Test
  void addsOneWeightForEachFeature() {
    // base, own brand, own suffix, whole word, a part, keyword, 2 digits, 2 hyphens, length 15
    assertEquals(111_125.223, score("paypal-login-24.shop"), 1e-9);
    // the whole label, another suffix, no keyword, length 6
    assertEquals(11_110.001, score("paypal.net"), 1e-9);
    // a shared brand weight, inside a word, length 7, a suffix of two labels
    assertEquals(221_220.002, score("myasana.vercel.app"), 1e-9);
    // Counts of the label with the match, not of the name; more than two digits count as two.
    assertEquals(11_130.202, score("paypal123.a-b-c.net"), 1e-9);
  }

  @Test
  void serviceLabelsAreIgnoredInSubdomainsOnly() {
    assertEquals(score("paypal.net"), score("www.paypal.net"));
    assertEquals(score("paypal.net"), score("mail.paypal.net"), "mail is a keyword");
    assertEquals(0, score("asana.other.net"));
    assertEquals(21_110.001, score("asana.net"), 1e-9);
    assertEquals(21_130.001 + 5, score("login.asana.x.net") + 21_135.001, 1e-9);
  }

  @Test
  void suppressedClassesAndOrdinaryWordsScoreZero() {
    assertEquals(0, score("wellsfargo-x.net"));
    assertTrue(score("mywellsfargo.net") > 0, "another class of the same brand");
    assertEquals(0, score("paypol.net"));
    assertTrue(score("paypel.net") > 0);
  }

  @Test
  void aNegativeSumIsZero() throws IOException {
    Files.writeString(json, CONFIG.replace("\"base\": 1000", "\"base\": -10110.5"));
    assertEquals(0, score("paypal.net"));
    assertEquals(14.513, score("paypal-login.net"), 1e-9);
  }

  @Test
  void featuresOfAMatch() {
    WeightScorer scorer = new WeightScorer(WeightConfig.load(json), index.watchlist());
    NormalizedName n = name("wellsfargo.a1.co.uk");
    Match m = new Match(2, 0, 0, 10, MatchType.EXACT, 0);
    MatchFeatures[] f = scorer.features(n, List.of(m, new Match(0, 0, 0, 6, MatchType.APPROX, 1)));
    assertEquals(
        new MatchFeatures(
            2, MatchClass.EXACT_WORD, Place.SUBDOMAIN, "co.uk", false, 0, 0, 10, true),
        f[0]);
    assertNull(f[1], "the brand is too short for APPROX");
    assertArrayEquals(new double[] {0}, scorer.scores(n, List.of(m)));
    assertEquals(0, scorer.scores(n, List.of()).length);
  }

  @Test
  void theHashCoversEveryFile() throws IOException {
    String before = WeightConfig.load(json).sha256();
    for (String file :
        List.of("keywords.txt", "services.txt", "stopwords.txt", "ordinary.txt", "scorer.json")) {
      Path path = json.resolveSibling(file);
      String text = Files.readString(path);
      Files.writeString(path, text + "\n");
      assertNotEquals(before, WeightConfig.load(json).sha256(), file);
      Files.writeString(path, text);
    }
    assertEquals(before, WeightConfig.load(json).sha256());
    assertEquals(0.25, NameScorer.load(json, index.watchlist()).scoreFloor());
  }

  @Test
  void badConfigurationsAreRefused() throws IOException {
    for (String[] change :
        new String[][] {
          {"\"logistic-regression\"", "\"other\""},
          {"\"base\": 1000,", ""},
          {"\"TYPO\": 300, ", ""},
          {"\"SUBDOMAIN\": 30", "\"SUBDOMAIN\": \"x\""},
          {"[0, 0.1, 0.2]", "[]"},
          {"[0, 0.1, 0.2]", "[0, null]"},
          {"[6, 9]", "[9, 6]"},
          {"[6, 9]", "[6]"},
          {"{\"paypal\": 10000}", "7"},
          {"\"scoreFloor\": 0.25", "\"scoreFloor\": 0"},
          {"\"approxMinBrandLength\": 7", "\"approxMinBrandLength\": 7.5"}
        }) {
      assertTrue(CONFIG.contains(change[0]), change[0]);
      Files.writeString(json, CONFIG.replace(change[0], change[1]));
      assertThrows(ScorerConfigException.class, () -> WeightConfig.load(json), change[1]);
    }
  }

  @Test
  void theCommittedConfigurationsLoad() {
    Watchlist w = index.watchlist();
    assertInstanceOf(Scorer.class, NameScorer.load(Path.of("../config/scorer-v1.json"), w));
    assertInstanceOf(WeightScorer.class, NameScorer.load(Path.of("../config/scorer-v2.json"), w));
    assertInstanceOf(PieceScorer.class, NameScorer.load(Path.of("../config/scorer-v3.json"), w));
    WeightConfig v2 = WeightConfig.load(Path.of("../config/scorer-v2.json"));
    assertNotNull(v2.brands());
    assertTrue(v2.serviceLabels().contains("autodiscover"));
  }
}
