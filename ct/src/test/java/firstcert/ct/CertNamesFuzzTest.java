package firstcert.ct;

import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Tag;

// jqwik reads only its own @Tag for properties; JUnit's @Tag keeps the Gradle filter consistent.
@Tag("fuzz")
@net.jqwik.api.Tag("fuzz")
class CertNamesFuzzTest {
  private static final List<LogEntry> ENTRIES =
      LeafDecoder.decode(Fixtures.dataTile(Fixtures.FULL_TILES.get(0), 256), 0).entries();

  /** A fixture entry with some certificate bytes XORed: extract returns or rejects. */
  @Property
  void mutatedCertificatesAreNamedOrRejected(@ForAll("mutated") LogEntry e) {
    try {
      CertNames.extract(e);
    } catch (MalformedEntryException allowed) {
      // rejected
    }
  }

  @Provide
  Arbitrary<LogEntry> mutated() {
    return Arbitraries.of(ENTRIES)
        .flatMap(e -> {
          Arbitrary<int[]> flip =
              Combinators.combine(
                      Arbitraries.integers().between(0, e.certOrTbsDer().length - 1),
                      Arbitraries.integers().between(1, 255))
                  .as((pos, x) -> new int[] {pos, x});
          return flip.list().ofMinSize(1).ofMaxSize(8).map(flips -> flip(e, flips));
        });
  }

  private static LogEntry flip(LogEntry e, List<int[]> flips) {
    byte[] der = e.certOrTbsDer().clone();
    for (int[] f : flips) {
      der[f[0]] ^= (byte) f[1];
    }
    return new LogEntry(
        e.index(), 0, e.type(), der, e.issuerKeyHash(), new ArrayList<>(), e.leafHash());
  }
}
