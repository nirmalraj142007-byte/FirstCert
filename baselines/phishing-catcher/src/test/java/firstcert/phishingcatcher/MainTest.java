// SPDX-License-Identifier: GPL-3.0-only
package firstcert.phishingcatcher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class MainTest {
  private final PhishingCatcherScorer original = new PhishingCatcherScorer();

  @Test
  void theBestNameOfEachDomain() {
    int better = original.score("paypal-login.example.com");
    Stream<String> lines =
        Stream.of(
            "example.com\texample.com",
            "example.com\tpaypal-login.example.com",
            "other.com\tother.com");
    assertEquals(Map.of("example.com", better), Main.best(lines, original, 65));
  }

  @Test
  void moreKeywordsAddTheirPointsButNeverReplaceTheOriginals() {
    PhishingCatcherScorer more = new PhishingCatcherScorer(Map.of("fedex", 60, "paypal", 1));
    assertEquals(original.score("fedex-x.com") + 60, more.score("fedex-x.com"));
    assertEquals(original.score("paypal-x.com"), more.score("paypal-x.com"));
  }
}
