package firstcert.core.oracle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
  void onlyExactIsImplemented() {
    NormalizedName n = name("paypal.com");
    assertEquals(List.of(), oracle.match(n, BRANDS, Set.of()));
    for (MatchType type : List.of(MatchType.TYPO, MatchType.APPROX)) {
      assertThrows(
          UnsupportedOperationException.class,
          () -> oracle.match(n, BRANDS, Set.of(MatchType.EXACT, type)));
    }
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
