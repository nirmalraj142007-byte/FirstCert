package firstcert.core.oracle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Expected values are written by hand: nothing else checks the oracle. */
class BruteForceOracleTest {
  private static final Watchlist BRANDS =
      new Watchlist(
          List.of(
              new Brand(0, "paypal", 1, 100),
              new Brand(1, "palace", 2, 100),
              new Brand(2, "aaa", 3, 100)),
          "TEST",
          "0".repeat(64));

  private final BruteForceOracle oracle = new BruteForceOracle(Set.of("paypal.com")::contains);

  @Test
  void findsOverlappingAndRepeatedBrandsInEveryLabel() {
    assertEquals(
        List.of(exact(0, 1, 2, 8), exact(1, 1, 5, 11), exact(2, 2, 0, 3), exact(2, 2, 1, 4)),
        match("www.x-paypalace.aaaa.co.uk"));
  }

  @Test
  void searchesTheSkeletonButNotThePublicSuffix() {
    assertEquals(List.of(exact(0, 0, 0, 6)), match("p\u0430yp\u00e0l.com"));
    Watchlist suffix =
        new Watchlist(List.of(new Brand(0, "blogspot", 1, 100)), "TEST", "0".repeat(64));
    assertEquals(
        List.of(), oracle.match(name("user.blogspot.com"), suffix, Set.of(MatchType.EXACT)));
  }

  @Test
  void skipsNamesOfTrancoDomains() {
    assertEquals(List.of(), match("paypal.com"));
    assertEquals(List.of(), match("login.paypal.com"));
    assertEquals(List.of(exact(0, 0, 0, 6)), match("paypal.net"));
  }

  @Test
  void approxIsOneEditInsideALongerLabel() {
    Watchlist w =
        new Watchlist(
            List.of(new Brand(0, "paypal", 1, 100), new Brand(1, "apple", 2, 100)),
            "TEST",
            "0".repeat(64));
    assertEquals(List.of(approx(0, 0, 2, 8)), approx("mypaypa1secure.net", w));
    assertEquals(List.of(approx(0, 0, 2, 9)), approx("mypay-palsecure.net", w));
    assertEquals(List.of(approx(0, 0, 2, 7)), approx("mypaypa.net", w));
    assertEquals(
        List.of(approx(0, 0, 0, 6), approx(0, 1, 2, 8)), approx("paypa1x.mypyapalx.net", w));
    // As long as the brand first, then one longer, then one shorter; then the leftmost.
    assertEquals(List.of(approx(0, 0, 10, 16)), approx("xpay-palxxpaypa1x.net", w));
    assertEquals(List.of(approx(0, 0, 6, 13)), approx("aypalxpay-palx.net", w));
    assertEquals(List.of(approx(0, 0, 1, 7)), approx("xpaypa1xxpaypa2x.net", w));
    // Two edits, a brand of five letters, a listed domain, and nothing asked for.
    assertEquals(List.of(), approx("mypyapa1secure.net", w));
    assertEquals(List.of(), approx("myapp1ex.net", w));
    assertEquals(List.of(), approx("mypaypa1x.paypal.com", w));
    assertEquals(List.of(), oracle.match(name("mypaypa1secure.net"), w, Set.of()));
  }

  @Test
  void aBrandThatIsExactOrATypoInTheLabelIsNotApproxThere() {
    Watchlist w = new Watchlist(List.of(new Brand(0, "paypal", 1, 100)), "TEST", "0".repeat(64));
    assertEquals(List.of(), approx("xpaypalsecure.net", w));
    assertEquals(List.of(), approx("paypal-xpaypa1x.net", w));
    assertEquals(List.of(), approx("paypa1-secure.net", w));
    // Typos are searched in the registrable label only.
    assertEquals(List.of(approx(0, 0, 0, 6)), approx("paypa1-secure.example.net", w));
    assertEquals(List.of(approx(0, 0, 0, 5)), approx("paypa1.example.net", w));
  }

  private List<Match> approx(String raw, Watchlist w) {
    return oracle.match(name(raw), w, Set.of(MatchType.APPROX));
  }

  private static Match approx(int brand, int label, int start, int end) {
    return new Match(brand, label, start, end, MatchType.APPROX, 1);
  }

  @Test
  void theDistanceCountsEditsAndSwaps() {
    assertEquals(0, BruteForceOracle.distance("paypal", "paypal"));
    assertEquals(1, BruteForceOracle.distance("paypa1", "paypal"));
    assertEquals(1, BruteForceOracle.distance("paypl", "paypal"));
    assertEquals(1, BruteForceOracle.distance("payppal", "paypal"));
    assertEquals(1, BruteForceOracle.distance("googel", "google"));
    assertEquals(2, BruteForceOracle.distance("welsfarg", "wellsfargo"));
    assertEquals(3, BruteForceOracle.distance("kitten", "sitting"));
    // The swapped pair may not be edited again; otherwise this would be 2.
    assertEquals(3, BruteForceOracle.distance("ca", "abc"));
    assertEquals(4, BruteForceOracle.distance("", "abcd"));
  }

  @Test
  void typosOfTheRegistrableLabelAndItsParts() {
    Watchlist w =
        new Watchlist(
            List.of(new Brand(0, "paypal", 1, 100), new Brand(1, "wellsfargo", 2, 100)),
            "TEST",
            "0".repeat(64));
    assertEquals(List.of(typo(0, 1, 0, 6, 1)), typos("paypa1.paypa1.net", w));
    assertEquals(List.of(typo(0, 0, 0, 7, 1)), typos("pay-pal.net", w));
    assertEquals(
        List.of(typo(1, 0, 3, 11, 2), typo(0, 0, 12, 17, 1)), typos("my-welsfarg-paypl.net", w));
    // Two edits in a short brand, the brand itself, and a token that contains it.
    assertEquals(List.of(), typos("pyapa1.net", w));
    assertEquals(List.of(), typos("paypal.net", w));
    assertEquals(List.of(), typos("paypall.net", w));
    assertEquals(List.of(), typos("paypa1.paypal.com", w));
  }

  @Test
  void tokensHaveFiveToTwentySixCharacters() {
    String longest = "abcdefghijklmnopqrstuvwx";
    Watchlist w =
        new Watchlist(
            List.of(new Brand(0, "apple", 1, 100), new Brand(1, longest, 2, 100)),
            "TEST",
            "0".repeat(64));
    assertEquals(List.of(), typos("appl.net", w));
    assertEquals(List.of(typo(0, 0, 0, 5, 1)), typos("app1e.net", w));
    assertEquals(List.of(typo(1, 0, 0, 26, 2)), typos("a1bcdefghijklmnopqrstuvw1x.net", w));
  }

  private List<Match> typos(String raw, Watchlist w) {
    return oracle.match(name(raw), w, Set.of(MatchType.TYPO));
  }

  private static Match typo(int brand, int label, int start, int end, int distance) {
    return new Match(brand, label, start, end, MatchType.TYPO, distance);
  }

  private List<Match> match(String raw) {
    return oracle.match(name(raw), BRANDS, Set.of(MatchType.EXACT));
  }

  private static NormalizedName name(String raw) {
    return assertInstanceOf(Normalized.class, new Normalizer().normalize(raw), raw).name();
  }

  private static Match exact(int brand, int label, int start, int end) {
    return new Match(brand, label, start, end, MatchType.EXACT, 0);
  }
}
