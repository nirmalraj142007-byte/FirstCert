package firstcert.core.normalize;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
  }

  @Test
  void dotLookalikesDoNotSplitTheLabel() {
    // U+A4F8 LISU LETTER TONE MYA TI has the skeleton ".", U+A4FA has "..".
    assertEquals("a?b.com", ok("a\ua4f8b.com").skeleton());
    assertEquals("a?b.com", ok("a\ua4fab.com").skeleton());
  }

  @Test
  void accentsAndStrokesAreDropped() {
    // Precomposed, then the same letter followed by a separate combining accent.
    for (String raw :
        List.of(
            "p\u00e0ypal.com",
            "pa\u0300ypal.com",
            "payp\u00e1l.com",
            "paypa\u0301l.com",
            "paypa\u0142.com",
            "p\u0430ypal.com")) {
      NormalizedName n = ok(raw);
      assertEquals("paypal.com", n.skeleton(), raw);
      assertEquals(raw, n.original());
      assertTrue(n.ascii().startsWith("xn--"), n.ascii());
    }
    assertEquals(ok("p\u00e0ypal.com").ascii(), ok("pa\u0300ypal.com").ascii());
    assertEquals("google.com", ok("g\u00f8\u00f8gle.com").skeleton());
    assertEquals("cafe.com", ok("caf\u00e9.com").skeleton());
  }

  @Test
  void aCharacterThatIsOnlyAMarkBecomesNothing() {
    // There is no precomposed q with an acute accent, so U+0301 survives NFC.
    assertEquals("quote.com", ok("q\u0301uote.com").skeleton());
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

  @Test
  void sharedHostingIsThePrivatePartOfThePublicSuffixList() {
    assertTrue(Normalizer.isPrivateSuffix("shop.vercel.app"));
    assertTrue(Normalizer.isPrivateSuffix("shop.pages.dev"));
    assertFalse(Normalizer.isPrivateSuffix("shop.app"));
    assertFalse(Normalizer.isPrivateSuffix("shop.co.uk"));
  }
}
