package firstcert.core.score;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import firstcert.core.score.PieceFeatures.Kind;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PieceScorerTest {
  private static final String CONFIG =
      """
      {
        "model": "hashed-linear",
        "base": -1,
        "weightsFile": "s.weights",
        "keywordsFile": "keywords.txt",
        "serviceLabelsFile": "services.txt",
        "stopwordsFile": "stopwords.txt",
        "ordinaryWordsFile": "ordinary.txt",
        "approxMinBrandLength": 7,
        "scoreFloor": 0.25
      }
      """;

  private final Normalizer normalizer = new Normalizer();
  private final Watchlist watchlist;
  private final BrandIndex index;
  private final Path json;

  PieceScorerTest(@TempDir Path dir) {
    json = dir.resolve("s.json");
    TrancoList list = TestWatchlists.list("popular.com");
    watchlist =
        new Watchlist(
            List.of(
                new Brand(0, "paypal", 91, 100),
                new Brand(1, "asana", 991, 1_000),
                new Brand(2, "wellsfargo", 9_991, 10_000),
                new Brand(3, "wellsfarga", 9_992, 10_000)),
            "TEST",
            list.fileSha256());
    index = BrandIndex.build(watchlist, list);
  }

  @BeforeEach
  void files() throws IOException {
    Files.writeString(json, CONFIG);
    Files.writeString(json.resolveSibling("keywords.txt"), "login\n");
    Files.writeString(json.resolveSibling("services.txt"), "www\nns1\n");
    Files.writeString(json.resolveSibling("stopwords.txt"), "asana EXACT_WORD\n");
    Files.writeString(json.resolveSibling("ordinary.txt"), "paypol\n");
    weights(Map.of(PieceFeatures.feature(Kind.SUFFIX, "shop"), 0.5f));
  }

  private void weights(Map<Integer, Float> table) throws IOException {
    ByteBuffer out = ByteBuffer.allocate(8 * table.size());
    new TreeMap<>(table).forEach((feature, weight) -> out.putInt(feature).putFloat(weight));
    Files.write(json.resolveSibling("s.weights"), out.array());
  }

  private NormalizedName name(String s) {
    return assertInstanceOf(Normalized.class, normalizer.normalize(s)).name();
  }

  private PieceFeatures.Name features(String s) {
    PieceConfig c = PieceConfig.load(json);
    FeatureExtractor matches =
        new FeatureExtractor(
            c.keywords(),
            c.serviceLabels(),
            c.suppressed(),
            c.ordinaryWords(),
            c.approxMinBrandLength(),
            watchlist);
    NormalizedName n = name(s);
    return new PieceFeatures(matches, watchlist).of(n, index.match(n));
  }

  private static int[] hashed(Object... kindsAndTexts) {
    return IntStream.range(0, kindsAndTexts.length / 2)
        .map(i ->
            PieceFeatures.feature((Kind) kindsAndTexts[2 * i], (String) kindsAndTexts[2 * i + 1]))
        .sorted()
        .distinct()
        .toArray();
  }

  private static int[] ofKind(PieceFeatures.Name name, Kind... kinds) {
    return Arrays.stream(name.features())
        .filter(f -> Arrays.stream(kinds).anyMatch(k -> f >>> PieceFeatures.KIND_SHIFT == k.code))
        .toArray();
  }

  @Test
  void everyFeatureOfANameWithoutABrand() {
    PieceFeatures.Name n = features("www.x1.a7-bc.co.uk");
    assertNull(n.best());
    assertArrayEquals(
        hashed(
            // the registrable label ^a0-bc$
            Kind.PIECE,
            "^a0",
            Kind.PIECE,
            "a0-",
            Kind.PIECE,
            "0-b",
            Kind.PIECE,
            "-bc",
            Kind.PIECE,
            "bc$",
            Kind.PIECE,
            "^a0-",
            Kind.PIECE,
            "a0-b",
            Kind.PIECE,
            "0-bc",
            Kind.PIECE,
            "-bc$",
            Kind.PIECE,
            "^a0-b",
            Kind.PIECE,
            "a0-bc",
            Kind.PIECE,
            "0-bc$",
            // the subdomain ^x0$, without the service label
            Kind.SUBDOMAIN_PIECE,
            "^x0",
            Kind.SUBDOMAIN_PIECE,
            "x0$",
            Kind.SUBDOMAIN_PIECE,
            "^x0$",
            Kind.SUBDOMAIN_LABEL,
            "x0",
            Kind.SUFFIX,
            "co.uk",
            Kind.SHAPE,
            "length 5",
            Kind.SHAPE_AND_SUFFIX,
            "length 5 co.uk",
            Kind.SHAPE,
            "digits 1",
            Kind.SHAPE_AND_SUFFIX,
            "digits 1 co.uk",
            Kind.SHAPE,
            "hyphens 1",
            Kind.SHAPE_AND_SUFFIX,
            "hyphens 1 co.uk",
            Kind.SHAPE,
            "longest 2",
            Kind.SHAPE_AND_SUFFIX,
            "longest 2 co.uk",
            Kind.SHAPE,
            "equal 2",
            Kind.SHAPE_AND_SUFFIX,
            "equal 2 co.uk"),
        n.features());
  }

  @Test
  void repeatedPiecesCountOnceAndLargeValuesAreJoined() {
    String label = "00000000000000-a-b-c-d-e-f--00000000000000000000000";
    assertArrayEquals(
        hashed(
            Kind.SHAPE,
            "length 40",
            Kind.SHAPE,
            "digits 10",
            Kind.SHAPE,
            "hyphens 5",
            Kind.SHAPE,
            "longest 23",
            Kind.SHAPE,
            "equal 5"),
        ofKind(features(label + ".com"), Kind.SHAPE));
    int[] all = features("aaaaaaaaaaaaaaaaaaaa.com").features();
    assertEquals(all.length, Arrays.stream(all).distinct().count());
    // ^aa aaa aa$ ^aaa aaaa aaa$ ^aaaa aaaaa aaaa$
    assertEquals(9, ofKind(features("aaaaaaaaaaaaaaaaaaaa.com"), Kind.PIECE).length);
  }

  @Test
  void onlyTheBestMatchGivesBrandFeatures() {
    assertArrayEquals(
        hashed(
            Kind.BRAND,
            "exact paypal",
            Kind.BRAND,
            "class EXACT_WORD",
            Kind.BRAND,
            "place PART",
            Kind.BRAND,
            "keyword"),
        ofKind(features("paypel.paypal-login.com"), Kind.BRAND));
    PieceFeatures.Name near = features("paypel.com");
    assertArrayEquals(
        hashed(Kind.BRAND, "near paypal", Kind.BRAND, "class TYPO", Kind.BRAND, "place WHOLE"),
        ofKind(near, Kind.BRAND));
    assertEquals(0, best(near).brandId());
    // An exact match of a worse brand beats a near one of a better brand.
    assertEquals(2, best(features("paypel-wellsfargo.com")).brandId());
    // The same class and distance: the longer brand, then the better rank.
    assertEquals(2, best(features("paypel.wellsfargx.com")).brandId());
    assertEquals(2, best(features("wellsfargx.com")).brandId());
  }

  private static Match best(PieceFeatures.Name n) {
    return Objects.requireNonNull(n.best());
  }

  @Test
  void ignoredMatchesGiveNoBrand() {
    assertNull(features("asana.com").best(), "a suppressed class");
    assertNotNull(features("myasana.com").best(), "another class of the same brand");
    assertNull(features("paypol.com").best(), "an ordinary word");
    NormalizedName n = name("x-paypel-y.com");
    PieceScorer scorer = new PieceScorer(PieceConfig.load(json), watchlist);
    Match tooShort = new Match(0, 0, 2, 8, MatchType.APPROX, 1);
    assertEquals(List.of(), scorer.rate(n, List.of(tooShort)));
  }

  @Test
  void theScoreIsTheSumOfTheWeights() throws IOException {
    weights(
        Map.of(
            PieceFeatures.feature(Kind.SUFFIX, "shop"), 2f,
            PieceFeatures.feature(Kind.PIECE, "^bad"), 0.75f,
            PieceFeatures.feature(Kind.BRAND, "exact paypal"), 4f,
            PieceFeatures.feature(Kind.SUBDOMAIN_LABEL, "x"), -9f));
    NameScorer scorer = NameScorer.load(json, watchlist);
    NormalizedName bad = name("bad1.shop");
    assertEquals(List.of(new ScoredMatch(null, 1.75)), scorer.rate(bad, index.match(bad)));
    NormalizedName brand = name("paypal.shop");
    List<Match> matches = index.match(brand);
    assertEquals(List.of(new ScoredMatch(matches.getFirst(), 5)), scorer.rate(brand, matches));
    assertEquals(5, scorer.score(brand, matches));
    NormalizedName fine = name("x.bad1.shop");
    assertEquals(List.of(), scorer.rate(fine, index.match(fine)), "negative and without a brand");
    NormalizedName fineBrand = name("x.paypal.shop");
    assertEquals(0, scorer.rate(fineBrand, index.match(fineBrand)).getFirst().score());
    assertEquals(0.25, scorer.scoreFloor());
  }

  @Test
  void theTableFindsEveryWeightAndNothingElse() {
    Random random = new Random(5);
    Map<Integer, Float> expected = new HashMap<>();
    while (expected.size() < 5_000) {
      expected.put(random.nextInt(), random.nextFloat() - 0.5f);
    }
    expected.put(0, 1f);
    ByteBuffer file = ByteBuffer.allocate(8 * expected.size());
    new TreeMap<>(expected).forEach((f, w) -> file.putInt(f).putFloat(w));
    PieceWeights table = new PieceWeights(file.array());
    assertEquals(expected.size(), table.size());
    expected.forEach((f, w) -> assertEquals(w, table.of(f)));
    for (int i = 0; i < 100_000; i++) {
      int f = random.nextInt();
      assertEquals(expected.getOrDefault(f, 0f), table.of(f));
    }
  }

  @Test
  void theHashCoversEveryFile() throws IOException {
    String before = PieceConfig.load(json).sha256();
    for (String file :
        List.of("keywords.txt", "services.txt", "stopwords.txt", "ordinary.txt", "s.json")) {
      Path path = json.resolveSibling(file);
      String text = Files.readString(path);
      Files.writeString(path, text + "\n");
      assertNotEquals(before, PieceConfig.load(json).sha256(), file);
      Files.writeString(path, text);
    }
    assertEquals(before, PieceConfig.load(json).sha256());
    weights(Map.of(1, 1f));
    assertNotEquals(before, PieceConfig.load(json).sha256());
  }

  @Test
  void badFilesAreRefused() throws IOException {
    for (String[] change :
        new String[][] {
          {"\"hashed-linear\"", "\"other\""},
          {"\"base\": -1,", ""},
          {"\"weightsFile\": \"s.weights\",", ""},
          {"\"scoreFloor\": 0.25", "\"scoreFloor\": 0"}
        }) {
      assertTrue(CONFIG.contains(change[0]), change[0]);
      Files.writeString(json, CONFIG.replace(change[0], change[1]));
      assertThrows(ScorerConfigException.class, () -> PieceConfig.load(json), change[1]);
    }
    for (byte[] file :
        List.of(
            new byte[0],
            new byte[9],
            ByteBuffer.allocate(16).putInt(2).putFloat(1).putInt(2).putFloat(1).array(),
            ByteBuffer.allocate(16).putInt(2).putFloat(1).putInt(1).putFloat(1).array(),
            ByteBuffer.allocate(8).putInt(2).putFloat(Float.NaN).array())) {
      assertThrows(ScorerConfigException.class, () -> new PieceWeights(file));
    }
  }

  /** The committed weights were trained with exactly these numbers. */
  @Test
  void hashesNeverChange() {
    assertEquals(0x0, PieceFeatures.feature(Kind.PIECE, "^pay") >>> PieceFeatures.KIND_SHIFT);
    assertEquals(0x6, PieceFeatures.feature(Kind.BRAND, "keyword") >>> PieceFeatures.KIND_SHIFT);
    assertEquals(PIECE_HASH, PieceFeatures.feature(Kind.PIECE, "^pay"));
    assertEquals(SUFFIX_HASH, PieceFeatures.feature(Kind.SUFFIX, "com"));
    assertFalse(PIECE_HASH == SUFFIX_HASH);
  }

  private static final int PIECE_HASH = 320701717;
  private static final int SUFFIX_HASH = 1860221081;
}
