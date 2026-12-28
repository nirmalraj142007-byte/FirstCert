package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertEquals;

import firstcert.core.match.MatchCases.Part;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MatchCasesTest {
  /** hu.net and exe.xyz are public suffixes, although hu.com and exe.com are ordinary domains. */
  @Test
  void aLabelThatMakesAPublicSuffixIsReplaced() {
    assertEquals("x.net", nameOf("hu", "net"));
    assertEquals("x.xyz", nameOf("exe", "xyz"));
    assertEquals("hu.com", nameOf("hu", "com"));
  }

  private static String nameOf(String label, String suffix) {
    Part other = new Part(9, 0, label, Map.of());
    return MatchCases.toCase(List.of("paypal"), List.of(), List.of(List.of(other)), suffix, false)
        .name();
  }
}
