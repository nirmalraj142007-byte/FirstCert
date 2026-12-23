package firstcert.core.normalize;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Tag;

// jqwik reads only its own @Tag for properties; JUnit's @Tag keeps the Gradle filter consistent.
@Tag("fuzz")
@net.jqwik.api.Tag("fuzz")
class NormalizerFuzzTest {
  private final Normalizer normalizer = new Normalizer();

  @Property
  void arbitraryStringsNeverThrow(@ForAll("anyChars") String raw) {
    assertNotNull(normalizer.normalize(raw));
  }

  @Property
  void arbitraryLabelsNeverThrow(@ForAll("dotted") String raw) {
    assertNotNull(normalizer.normalize(raw));
  }

  /** Every UTF-16 code unit, lone surrogates included. */
  @Provide
  Arbitrary<String> anyChars() {
    return units().list().ofMaxSize(300).map(NormalizerFuzzTest::join);
  }

  /** Name-shaped input, so that the IDNA and suffix code is reached. */
  @Provide
  Arbitrary<String> dotted() {
    Arbitrary<String> junk = units().list().ofMaxSize(8).map(NormalizerFuzzTest::join);
    Arbitrary<String> codePoints = Arbitraries.strings().all().ofMaxLength(8);
    Arbitrary<String> label =
        Arbitraries.oneOf(
            junk,
            codePoints,
            codePoints.map(s -> "xn--" + s),
            Arbitraries.of("*", "", "com", "co", "uk", "xn--", "a", "-"));
    return label.list().ofMinSize(1).ofMaxSize(6).map(l -> String.join(".", l));
  }

  private static Arbitrary<String> units() {
    return Arbitraries.integers().between(0, 0xFFFF).map(i -> String.valueOf((char) i.intValue()));
  }

  private static String join(java.util.List<String> parts) {
    return String.join("", parts);
  }
}
