package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.hash.Hashing;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import firstcert.core.watchlist.WatchlistException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TrancoFilterTest {
  private final Normalizer normalizer = new Normalizer();

  @Test
  void holdsTheSipHashOfEachRegistrableDomain() {
    TrancoList list =
        TestWatchlists.list("paypal.com", "www.amazon.co.uk", "blogspot.com", "xn--pypal-4ve.com");
    TrancoFilter filter = TrancoFilter.build(list, 1, 2);
    long[] expected =
        List.of("paypal.com", "amazon.co.uk", "xn--pypal-4ve.com").stream()
            .mapToLong(d ->
                Hashing.sipHash24(1, 2).hashBytes(d.getBytes(StandardCharsets.US_ASCII)).asLong())
            .sorted()
            .toArray();
    assertArrayEquals(expected, filter.fingerprints);
    assertTrue(filter.contains("amazon.co.uk"));
    // A public suffix is not a registrable domain.
    assertFalse(filter.contains("blogspot.com"));
    assertFalse(filter.contains("paypal.net"));
  }

  @Test
  void eachBuildDrawsItsOwnKey() {
    TrancoList list = TestWatchlists.list("paypal.com");
    Watchlist w = new Watchlist(List.of(), "T", list.fileSha256());
    Set<Long> halves = new HashSet<>();
    Set<Long> fingerprints = new HashSet<>();
    for (int i = 0; i < 20; i++) {
      TrancoFilter filter = BrandIndex.build(w, list).tranco();
      halves.add(filter.k0);
      halves.add(filter.k1);
      fingerprints.add(filter.fingerprints[0]);
    }
    assertEquals(40, halves.size());
    assertEquals(20, fingerprints.size());
  }

  /** The key decides only how the list is stored, never what is reported. */
  @Test
  void twoBuildsDifferInKeyButNotInMatches() {
    Watchlist v0 = TestWatchlists.v0();
    TrancoList list = TestWatchlists.v0List();
    BrandIndex a = BrandIndex.build(v0, list);
    BrandIndex b = BrandIndex.build(v0, list);
    assertFalse(a.tranco().k0 == b.tranco().k0 && a.tranco().k1 == b.tranco().k1);
    assertFalse(Arrays.equals(a.tranco().fingerprints, b.tranco().fingerprints));
    assertTrue(a.tranco().fingerprints.length > 900_000);

    int reported = 0;
    for (Brand brand : v0.brands()) {
      String label = brand.label();
      for (String raw :
          List.of(
              label + ".com",
              "www." + label + ".net",
              "login-" + label + "-secure.com",
              label.replace('a', '\u0430') + ".com")) {
        // A label with a trailing or doubled hyphen may not survive as an IDN.
        if (normalizer.normalize(raw) instanceof Normalized(NormalizedName n)) {
          List<Match> matches = a.match(n);
          assertEquals(matches, b.match(n), raw);
          reported += matches.isEmpty() ? 0 : 1;
        }
      }
    }
    assertTrue(reported > 10_000, "names with a match: " + reported);

    for (BrandIndex index : List.of(a, b)) {
      assertEquals(List.of(), index.match(name("paypal.com")));
      assertEquals(List.of(), index.match(name("www.paypal.com")));
      assertFalse(index.match(name("login-paypal-secure.com")).isEmpty());
    }
  }

  @Test
  void anotherListFileIsRefused() {
    TrancoList list = TestWatchlists.list("paypal.com");
    assertEquals(
        WatchlistException.Reason.TRANCO_MISMATCH,
        assertThrows(WatchlistException.class, () -> BrandIndex.build(TestWatchlists.v0(), list))
            .reason());
  }

  private NormalizedName name(String raw) {
    return assertInstanceOf(Normalized.class, normalizer.normalize(raw), raw).name();
  }
}
