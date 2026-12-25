package firstcert.core.baseline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.match.TestWatchlists;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.watchlist.Watchlist;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.CharRange;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.StringLength;
import org.junit.jupiter.api.Test;

class BaselineMatcherTest {
  private static final Watchlist BRANDS =
      TestWatchlists.of(List.of("paypal", "wellsfargo", "pay-pal"));

  private final NaiveMatcher naive = new NaiveMatcher(BRANDS, "paypal.com"::equals);

  private static NormalizedName name(String raw) {
    return assertInstanceOf(Normalized.class, new Normalizer().normalize(raw), raw).name();
  }

  private static Match typo(int brand, int label, int start, int end, int distance) {
    return new Match(brand, label, start, end, MatchType.TYPO, distance);
  }

  @Test
  void findsOneEditInAShortBrandAndTwoInALongOne() {
    assertEquals(List.of(typo(0, 0, 0, 5, 1)), naive.matchTypo(name("paypl.net")));
    assertEquals(List.of(typo(1, 1, 6, 14, 2)), naive.matchTypo(name("www.login-welsfarg.net")));
    assertEquals(List.of(), naive.matchTypo(name("pyapl.net")));
  }

  @Test
  void searchesTheWholeLabelAndOnlyTheRegistrableOne() {
    // pay-pal is paypal with one hyphen; its parts are too short for any brand.
    assertEquals(List.of(typo(0, 0, 0, 7, 1)), naive.matchTypo(name("pay-pal.net")));
    assertEquals(List.of(), naive.matchTypo(name("paypl.example.net")));
  }

  @Test
  void leavesOutExactTokensAndListedDomains() {
    assertEquals(List.of(), naive.matchTypo(name("wellsfargo.net")));
    assertEquals(List.of(), naive.matchExact(name("paypal.com")));
    assertEquals(List.of(), naive.matchTypo(name("paypl.paypal.com")));
  }

  @Test
  void anEmptyWatchlistMatchesNothing() {
    Watchlist none = TestWatchlists.of(List.of());
    assertEquals(
        List.of(), new AhoCorasickMatcher(none, d -> false).matchExact(name("paypal.net")));
    assertEquals(List.of(), new NaiveMatcher(none, d -> false).matchExact(name("paypal.net")));
  }

  @Property
  void theThresholdedDistanceIsTheDistanceCutAtKPlusOne(
      @ForAll @CharRange(from = 'a', to = 'c') @StringLength(max = 14) String a,
      @ForAll @CharRange(from = 'a', to = 'c') @StringLength(max = 14) String b,
      @ForAll @IntRange(min = 0, max = 3) int k) {
    assertEquals(Math.min(levenshtein(a, b), k + 1), NaiveMatcher.distance(a, b, k));
  }

  /** The full table, as in a textbook. */
  private static int levenshtein(String a, String b) {
    int[][] d = new int[a.length() + 1][b.length() + 1];
    for (int i = 0; i <= a.length(); i++) {
      for (int j = 0; j <= b.length(); j++) {
        d[i][j] =
            i == 0 || j == 0
                ? i + j
                : Math.min(
                    d[i - 1][j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1),
                    Math.min(d[i - 1][j], d[i][j - 1]) + 1);
      }
    }
    return d[a.length()][b.length()];
  }
}
