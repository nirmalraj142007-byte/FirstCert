package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.oracle.BruteForceOracle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The typo search; {@link ApproxContainmentTest} has the approximate one. */
class DeleteKeyIndexTest {
  private static final int PAYPAL = 0;
  private static final int GOOGLE = 1;
  private static final int AMAZON = 2;
  private static final int WELLSFARGO = 3;
  private static final int LONGEST = 4;
  private static final int APPLE = 5;
  private static final String LONGEST_LABEL = "abcdefghijklmnopqrstuvwx";

  private final Normalizer normalizer = new Normalizer();
  private final BrandIndex index =
      TestWatchlists.index(
          List.of("paypal", "google", "amazon", "wellsfargo", LONGEST_LABEL, "apple"),
          "paypal.com",
          "paypa1.org");

  @Test
  void oneEditOfEachKind() {
    assertEquals(List.of(typo(PAYPAL, 0, 0, 6, 1)), match("paypa1.com")); // substitution
    assertEquals(List.of(typo(GOOGLE, 0, 0, 6, 1)), match("googel.com")); // swap
    assertEquals(List.of(typo(AMAZON, 0, 0, 6, 1)), match("amazom.com"));
    assertEquals(List.of(typo(PAYPAL, 0, 0, 5, 1)), match("paypl.com")); // deletion
    assertEquals(List.of(typo(AMAZON, 0, 0, 7, 1)), match("amaazon.com")); // insertion
  }

  @Test
  void aBrandInsideTheTokenIsExactAndNeverATypo() {
    assertEquals(List.of(exact(AMAZON, 0, 0, 6)), match("amazonn.com"));
    assertEquals(List.of(exact(PAYPAL, 0, 0, 6)), match("paypalsecure.com"));
    assertEquals(List.of(exact(PAYPAL, 0, 0, 6)), match("paypal.net"));
    // The rule is per token: here one part is a typo and another one is the brand.
    assertEquals(
        List.of(exact(PAYPAL, 0, 6, 12), typo(PAYPAL, 0, 0, 5, 1)), match("paypl-paypal.com"));
  }

  @Test
  void twoEditsOnlyInBrandsOfTenCharactersAndMore() {
    assertEquals(List.of(typo(WELLSFARGO, 0, 0, 8, 2)), match("welsfarg.com"));
    assertEquals(List.of(typo(WELLSFARGO, 0, 0, 12, 2)), match("welllsfarrgo.com"));
    assertEquals(List.of(), match("pyapa1.com"));
    assertEquals(List.of(), match("wellsxxxgo.com"));
  }

  @Test
  void tokensHaveFiveToTwentySixCharacters() {
    String twoAdded = "abcdefxghijklmnopqxrstuvwx";
    assertEquals(26, twoAdded.length());
    assertEquals(List.of(typo(LONGEST, 0, 0, 26, 2)), match(twoAdded + ".com"));
    // Known limit: one letter missing from a brand of five gives a token of four.
    assertEquals(List.of(), match("appl.com"));
    assertEquals(List.of(typo(APPLE, 0, 0, 5, 1)), match("app1e.com"));
  }

  @Test
  void theWholeLabelAndItsPartsAreTokens() {
    assertEquals(List.of(typo(PAYPAL, 0, 6, 12, 1)), match("login-paypa1-secure.com"));
    assertEquals(List.of(typo(PAYPAL, 0, 0, 7, 1)), match("pay-pal.com"));
    assertEquals(
        List.of(typo(PAYPAL, 0, 0, 6, 1), typo(PAYPAL, 0, 7, 12, 1)), match("paypa1-paypl.com"));
  }

  @Test
  void onlyTheRegistrableLabelIsSearchedAndNoTrancoDomain() {
    assertEquals(List.of(typo(PAYPAL, 1, 0, 6, 1)), match("www.paypa1.com"));
    assertEquals(List.of(), match("paypa1.example.com"));
    assertEquals(List.of(), match("paypa1.org"));
  }

  @Test
  void theTokenIsTakenFromTheSkeleton() {
    // Cyrillic a, and one letter too many: the ASCII form is punycode.
    assertEquals(List.of(typo(PAYPAL, 0, 0, 7, 1)), match("p\u0430yppal.com"));
  }

  @Test
  void aSearchStopsWhenTheBudgetIsUsedUp() {
    byte[] token = ascii("paypa1");
    List<Integer> found = new ArrayList<>();
    MatchSink sink = (brand, label, start, end, type, distance) -> found.add(brand);
    // The token itself and six deletions.
    ProbeBudget enough = new ProbeBudget(7);
    index.deleteKeys().findTypos(token, 0, 0, sink, enough);
    assertEquals(List.of(PAYPAL), found);
    assertEquals(0, enough.remaining());
    assertTrue(!enough.exceeded());

    found.clear();
    ProbeBudget none = new ProbeBudget(0);
    index.deleteKeys().findTypos(token, 0, 0, sink, none);
    assertEquals(List.of(), found);
    assertTrue(none.exceeded());
  }

  @Test
  void paddingWithSubdomainsCannotHideATypo() {
    List<String> brands = new ArrayList<>(List.of("paypal"));
    for (int length = 5; length <= 24; length++) {
      brands.add("z".repeat(length));
    }
    BrandIndex wide = TestWatchlists.index(brands);
    // One ae ligature is two skeleton characters, so these labels have 90.
    String padding = String.join(".", Collections.nCopies(3, "\u00e6".repeat(45)));
    assertEquals(List.of(typo(PAYPAL, 3, 0, 6, 1)), wide.match(name(padding + ".paypa1.com")));
    assertEquals(1, wide.probeOverflows());
  }

  @Test
  void theTableIsHalfFullAndNotRoundedUp() {
    for (int n : new int[] {1, 2, 3, 9, 100}) {
      List<String> labels = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        labels.add("brand" + i);
      }
      DeleteKeyIndex d = DeleteKeyIndex.build(TestWatchlists.of(labels), 1, 2);
      assertEquals(2 * d.keys(), d.table.length);
      assertEquals(d.sharedKeys() + 1, d.postingStart.length);
      assertEquals(d.postings.length, d.postingStart[d.sharedKeys()]);
    }
    DeleteKeyIndex none = DeleteKeyIndex.build(TestWatchlists.of(List.of()), 1, 2);
    assertEquals(0, none.keys());
    assertEquals(0, none.candidates(ascii("paypal")).length);
  }

  @Test
  void aKeyOfOneBrandIsInTheTableAndOnlySharedKeysHavePostings() {
    // paypal and its six deletions, no two of them alike.
    DeleteKeyIndex one = DeleteKeyIndex.build(TestWatchlists.of(List.of("paypal")), 1, 2);
    assertEquals(7, one.keys());
    assertEquals(0, one.sharedKeys());
    assertEquals(0, one.postings.length);
    assertArrayEquals(new int[] {0}, one.candidates(ascii("paypa1")));
    // aaaaaaaaaa, nine and eight letters: equal strings count once.
    assertEquals(3, DeleteKeyIndex.build(TestWatchlists.of(List.of("a".repeat(10))), 1, 2).keys());
    // Without the last character all three brands give "brand".
    DeleteKeyIndex three =
        DeleteKeyIndex.build(TestWatchlists.of(List.of("brand1", "brand2", "brand3")), 1, 2);
    assertEquals(3 * 6 + 1, three.keys());
    assertEquals(1, three.sharedKeys());
    assertArrayEquals(new int[] {0, 1, 2}, three.postings);
    assertArrayEquals(new int[] {0, 1, 2}, three.candidates(ascii("brandx")));
    assertArrayEquals(new int[] {1}, three.candidates(ascii("bran2")));
  }

  /** The lengths around the one from which a token needs two deletions. */
  @Test
  void shortTokensOfLongBrandsAreFoundWithOneDeletion() {
    assertEquals(List.of(typo(WELLSFARGO, 0, 0, 8, 2)), match("wellsfar.com")); // two missing
    assertEquals(List.of(typo(WELLSFARGO, 0, 0, 9, 2)), match("wellsfagr.com")); // swap, missing
    assertEquals(List.of(typo(WELLSFARGO, 0, 0, 9, 2)), match("wel1sfarg.com"));
    assertEquals(List.of(typo(WELLSFARGO, 0, 0, 10, 2)), match("wel1sfarqo.com"));
    assertEquals(List.of(typo(WELLSFARGO, 0, 0, 10, 2)), match("ewllsfarog.com"));
  }

  @Test
  void eachBuildDrawsItsOwnKeyAndTheMatchesStayTheSame() {
    BrandIndex other =
        TestWatchlists.index(
            List.of("paypal", "google", "amazon", "wellsfargo", LONGEST_LABEL, "apple"));
    assertTrue(index.deleteKeys().k0 != other.deleteKeys().k0);
    assertTrue(index.deleteKeys().k1 != other.deleteKeys().k1);
    assertTrue(index.deleteKeys().k0 != index.tranco().k0);
    assertEquals(match("login-paypa1-secure.com"), other.match(name("login-paypa1-secure.com")));
  }

  /** The committed watchlist, whose keys have many more brands each than the random lists. */
  @Test
  void typosOfTheCommittedWatchlistEqualTheOracle() {
    BrandIndex v0 = BrandIndex.build(TestWatchlists.v0(), TestWatchlists.v0List());
    BruteForceOracle oracle = new BruteForceOracle(v0::isTrancoDomain);
    int typos = 0;
    for (int i = 0; i < v0.watchlist().brands().size(); i += 100) {
      String b = v0.watchlist().brands().get(i).label();
      String swapped = b.charAt(1) + b.substring(0, 1) + b.substring(2);
      if (normalizer.normalize("my-" + swapped + "x.top") instanceof Normalized(var n)) {
        Set<Match> expected =
            new HashSet<>(oracle.match(n, v0.watchlist(), Set.of(MatchType.EXACT, MatchType.TYPO)));
        assertEquals(expected, new HashSet<>(v0.matchExactAndTypo(n)), n.skeleton());
        typos += (int) expected.stream().filter(m -> m.type() == MatchType.TYPO).count();
      }
    }
    assertTrue(typos > 20, "only " + typos + " typos");
  }

  private List<Match> match(String raw) {
    return index.matchExactAndTypo(name(raw));
  }

  private NormalizedName name(String raw) {
    return assertInstanceOf(Normalized.class, normalizer.normalize(raw), raw).name();
  }

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  private static Match exact(int brand, int label, int start, int end) {
    return new Match(brand, label, start, end, MatchType.EXACT, 0);
  }

  private static Match typo(int brand, int label, int start, int end, int distance) {
    return new Match(brand, label, start, end, MatchType.TYPO, distance);
  }
}
