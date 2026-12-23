package firstcert.core.normalize;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class NormalizerTest {
  private final Normalizer normalizer = new Normalizer();

  @Test
  void wildcardAndMixedCase() {
    NormalizedName n = ok("*.PayPal-Login.com");
    assertEquals("*.PayPal-Login.com", n.original());
    assertEquals("paypal-login.com", n.ascii());
    assertEquals("paypal-login.com", n.skeleton());
    assertEquals("paypal-login.com", n.registrable());
    assertEquals("paypal-login", n.registrableLabel());
    assertEquals(List.of(), n.subdomainLabels());
    assertTrue(n.wildcard());
  }

  @Test
  void cyrillicLookalikeHasTheBrandSkeleton() {
    // U+0430 CYRILLIC SMALL LETTER A in place of the first "a".
    NormalizedName n = ok("xn--pypal-4ve.com");
    assertEquals("xn--pypal-4ve.com", n.ascii());
    assertEquals("paypal.com", n.skeleton());
    assertEquals("xn--pypal-4ve.com", n.registrable());

    NormalizedName fromUnicode = ok("p\u0430ypal.com");
    assertEquals(n.ascii(), fromUnicode.ascii());
    assertEquals(n.skeleton(), fromUnicode.skeleton());
  }

  @Test
  void asciiIsNeverRewritten() {
    for (String name : List.of("paypal.com", "amazon.com", "paypa1.com", "g00gle.com")) {
      assertEquals(name, ok(name).skeleton());
    }
    assertEquals("a.b_c.com", ok("a.b_c.com").skeleton());
  }

  @Test
  void nonAsciiOutsideTheAlphabetBecomesQuestionMark() {
    assertEquals("caf?.com", ok("caf\u4e2d.com").skeleton());
    // U+00E9 decomposes into e plus a combining accent.
    assertEquals("cafe?.com", ok("caf\u00e9.com").skeleton());
  }

  @Test
  void deviationCharactersAreValidIdn() {
    NormalizedName n = ok("xn--strae-oqa.de");
    assertEquals("xn--strae-oqa.de", n.ascii());
    assertEquals("stra?e.de", n.skeleton());
  }

  @Test
  void brokenPunycodeIsInvalidIdn() {
    assertEquals(RejectReason.INVALID_IDN, reason("xn--a.com"));
    assertEquals(RejectReason.INVALID_IDN, reason("xn--.com"));
    assertEquals(RejectReason.INVALID_IDN, reason("www.xn--abc-.com"));
  }

  @Test
  void hyphensThatUts46RefusesAreFineInAsciiLabels() {
    assertEquals("googlevideo.com", ok("r3---sn-abc.googlevideo.com").registrable());
  }

  @Test
  void lengthLimits() {
    assertEquals(RejectReason.LABEL_TOO_LONG, reason("a".repeat(64) + ".com"));
    ok("a".repeat(63) + ".com");
    assertEquals(RejectReason.TOO_LONG, reason("a.".repeat(126) + "com"));
    // 63 characters of input, over 63 once encoded as punycode.
    assertEquals(RejectReason.LABEL_TOO_LONG, reason("\u00e9\u4e2d".repeat(31) + ".com"));
  }

  @Test
  void rejectReasons() {
    assertEquals(RejectReason.EMPTY, reason(""));
    assertEquals(RejectReason.EMPTY, reason("*."));
    assertEquals(RejectReason.NO_PUBLIC_SUFFIX, reason("localhost"));
    assertEquals(RejectReason.NO_PUBLIC_SUFFIX, reason("co.uk"));
    for (String bad :
        List.of(
            "a..b.com",
            "a.com..",
            "*.a.com..",
            ".com",
            "a b.com",
            "1.2.3.4",
            "::1",
            "*.*.a.com",
            "_x.a.com")) {
      assertEquals(RejectReason.INVALID_SYNTAX, reason(bad), bad);
    }
  }

  @Test
  void privateSuffixesArePublic() {
    NormalizedName n = ok("www.user.blogspot.com");
    assertEquals("user.blogspot.com", n.registrable());
    assertEquals("user", n.registrableLabel());
    assertEquals(List.of("www"), n.subdomainLabels());
    assertEquals("user.blogspot.com", ok("user.blogspot.com").registrable());
  }

  @Test
  void trailingDotIsDropped() {
    assertEquals("example.com", ok("example.com.").ascii());
  }

  private NormalizedName ok(String raw) {
    return assertInstanceOf(Normalized.class, normalizer.normalize(raw), raw).name();
  }

  private RejectReason reason(String raw) {
    return assertInstanceOf(Rejected.class, normalizer.normalize(raw), raw).reason();
  }
}
