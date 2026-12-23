package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.watchlist.Watchlist;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ContainmentIndexTest {
  private static final int PAYPAL = 0;
  private static final int AMAZON = 1;
  private static final int AMAZONAWS = 2;
  private static final int PALACE = 3;

  private final Normalizer normalizer = new Normalizer();
  private final BrandIndex index =
      BrandIndex.build(
          TestWatchlists.of(
              List.of("paypal", "amazon", "amazonaws", "palace"), "paypal.com", "amazon.co.uk"));

  @Test
  void brandInsideTheRegistrableLabel() {
    assertEquals(List.of(exact(PAYPAL, 0, 6, 12)), match("login-paypal-secure.com"));
  }

  @Test
  void brandAtLabelStartAndEnd() {
    assertEquals(List.of(exact(PAYPAL, 0, 0, 6)), match("paypal-login.com"));
    assertEquals(List.of(exact(PAYPAL, 0, 6, 12)), match("login-paypal.com"));
    assertEquals(List.of(exact(PAYPAL, 0, 0, 6)), match("paypal.net"));
  }

  @Test
  void overlappingAndRepeatedBrands() {
    assertEquals(
        Set.of(exact(AMAZON, 0, 0, 6), exact(AMAZONAWS, 0, 0, 9)),
        Set.copyOf(match("amazonaws-login.com")));
    // paypal and palace share "pal".
    assertEquals(
        Set.of(exact(PAYPAL, 0, 0, 6), exact(PALACE, 0, 3, 9)), Set.copyOf(match("paypalace.com")));
    assertEquals(
        List.of(exact(PAYPAL, 0, 0, 6), exact(PAYPAL, 0, 6, 12)), match("paypalpaypal.com"));
  }

  @Test
  void subdomainLabelsAreSearchedAfterTheRegistrableLabel() {
    assertEquals(
        List.of(exact(AMAZON, 2, 0, 6), exact(PAYPAL, 1, 2, 8)),
        match("www.x-paypal.amazon-x.co.uk"));
  }

  @Test
  void thePublicSuffixIsNotSearched() {
    BrandIndex blogspot = BrandIndex.build(TestWatchlists.of(List.of("blogspot")));
    assertEquals(List.of(), blogspot.match(name("user.blogspot.com")));
    assertEquals(1, blogspot.match(name("blogspot.user.net")).size());
  }

  @Test
  void trancoDomainsAndTheirSubdomainsNeverMatch() {
    assertEquals(List.of(), match("paypal.com"));
    assertEquals(List.of(), match("www.paypal.com"));
    assertEquals(List.of(), match("*.paypal.com"));
    assertEquals(List.of(), match("amazon.co.uk"));
    assertEquals(List.of(exact(PAYPAL, 0, 0, 6)), match("paypal.com.evil.net"));
  }

  @Test
  void lookalikeLettersMatchThroughTheSkeleton() {
    // Cyrillic a: the ASCII form is punycode, so its registrable domain is not paypal.com.
    assertEquals(List.of(exact(PAYPAL, 0, 0, 6)), match("xn--pypal-4ve.com"));
    assertEquals(List.of(exact(PAYPAL, 0, 0, 6)), match("p\u0430ypal.com"));
    assertEquals(List.of(exact(PAYPAL, 0, 6, 12)), match("login-p\u00e0ypal.com"));
  }

  @Test
  void aDotLookalikeDoesNotShiftTheLabels() {
    // U+A4F8 looks like a dot; were it one, "evil" would be taken for the registrable label.
    assertEquals(List.of(exact(PAYPAL, 0, 0, 6)), match("paypal.a\ua4f8evil.com"));
  }

  @Test
  void probeCapStopsLongNamesAndIsCounted() {
    // Each ae ligature is one character in the certificate and two in the skeleton.
    String padding = "\u00e6".repeat(45);
    List<String> lengths = new ArrayList<>(List.of("paypal"));
    for (int length = 7; length <= 24; length++) {
      lengths.add("z".repeat(length));
    }
    BrandIndex wide = BrandIndex.build(TestWatchlists.of(lengths));
    NormalizedName longName =
        name("paypal." + String.join(".", Collections.nCopies(3, padding)) + ".paypal-x.com");
    assertTrue(
        List.of(longName.skeleton().split("\\.")).stream()
                .mapToLong(l -> wide.containment().probes(l.length()))
                .sum()
            > BrandIndex.MAX_PROBES);
    // The registrable label comes first; the far-left paypal is behind the cap.
    assertEquals(List.of(exact(PAYPAL, 4, 0, 6)), wide.match(longName));
    assertEquals(1, wide.probeCapOverflows());
    wide.match(name("login-paypal.com"));
    assertEquals(1, wide.probeCapOverflows());
  }

  @Test
  void findStopsAfterItsProbeBudget() {
    ContainmentIndex c = ContainmentIndex.build(TestWatchlists.of(List.of("paypal")), 12345);
    byte[] label = "x-paypal".getBytes(StandardCharsets.US_ASCII);
    assertEquals(3, c.probes(label.length));
    List<Integer> starts = new ArrayList<>();
    MatchSink sink = (brand, labelIndex, start, end, type, distance) -> starts.add(start);
    c.find(label, 0, sink, 2);
    assertEquals(List.of(), starts);
    c.find(label, 0, sink, 3);
    assertEquals(List.of(2), starts);
  }

  @Test
  void emptyWatchlistAndEmptyLabel() {
    BrandIndex empty = BrandIndex.build(TestWatchlists.of(List.of()));
    assertEquals(List.of(), empty.match(name("login-paypal.com")));
    ContainmentIndex c = ContainmentIndex.build(TestWatchlists.of(List.of("paypal")), 3);
    c.candidates(
        new byte[0],
        x -> {
          throw new AssertionError("no candidates expected");
        });
  }

  @Test
  void tableIsAtMostHalfFullAndTheBaseIsOdd() {
    for (int n : new int[] {1, 2, 3, 4, 5, 8, 9}) {
      List<String> labels = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        labels.add("brand" + i);
      }
      Watchlist w = TestWatchlists.of(labels);
      ContainmentIndex c = ContainmentIndex.build(w, 7);
      assertEquals(1, Integer.bitCount(c.table.length));
      assertTrue(c.table.length >= 2 * n);
      assertEquals(n, Arrays.stream(c.table).filter(s -> s != 0).count());
      assertThrows(IllegalArgumentException.class, () -> ContainmentIndex.build(w, 8));
    }
  }

  @Test
  void eachBuildDrawsItsOwnBase() {
    Watchlist w = TestWatchlists.of(List.of("paypal"));
    Set<Long> bases =
        IntStream.range(0, 20)
            .mapToObj(i -> BrandIndex.build(w).containment().base())
            .collect(Collectors.toSet());
    assertEquals(20, bases.size());
    assertTrue(bases.stream().allMatch(b -> (b & 1) == 1));
  }

  private List<Match> match(String raw) {
    return index.match(name(raw));
  }

  private NormalizedName name(String raw) {
    return assertInstanceOf(Normalized.class, normalizer.normalize(raw), raw).name();
  }

  private static Match exact(int brand, int label, int start, int end) {
    return new Match(brand, label, start, end, MatchType.EXACT, 0);
  }
}
