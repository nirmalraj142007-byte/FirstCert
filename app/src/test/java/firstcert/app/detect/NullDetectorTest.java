package firstcert.app.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.detect.NullDetector.Domains;
import java.time.LocalDate;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NullDetectorTest {
  private static final LocalDate DAY = LocalDate.of(2027, 1, 1);

  private static double places(LocalDate day, Domains among, double k) {
    return IntStream.range(0, among.perDay())
        .parallel()
        .filter(i -> NullDetector.catches(day, "d" + i + ".com", among, k))
        .count();
  }

  /** With as many domains as the day is assumed to have, it gives K places, up to chance. */
  @ParameterizedTest
  @CsvSource({"ALL,500", "ALL,2000", "ALL,1234.5", "OWN,500"})
  void givesAsManyPlacesAsAllowed(Domains among, double k) {
    assertEquals(k, places(DAY, among, k), 4 * Math.sqrt(k));
  }

  @Test
  void aLargerBudgetOnlyAddsDomains() {
    for (int i = 0; i < 200_000; i++) {
      String domain = "d" + i + ".com";
      if (NullDetector.catches(DAY, domain, Domains.ALL, 500)) {
        assertTrue(NullDetector.catches(DAY, domain, Domains.ALL, 2_000), domain);
      }
    }
  }

  @Test
  void everyDayHasAnOrderOfItsOwn() {
    double both =
        IntStream.range(0, 1_000_000)
            .filter(i ->
                NullDetector.position(DAY, "d" + i + ".com") < 0.1
                    && NullDetector.position(DAY.plusDays(1), "d" + i + ".com") < 0.1)
            .count();
    assertEquals(10_000, both, 500);
  }

  /** The order is part of the evaluation: it must never change. */
  @Test
  void theOrderIsFixed() {
    assertEquals(0.7080313559614697, NullDetector.position(DAY, "example.com"));
  }

  @Test
  void refusesABudgetThatMakesNoSense() {
    for (double k : new double[] {0, -1, Double.NaN, 3_000_000}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> NullDetector.catches(DAY, "example.com", Domains.ALL, k));
    }
  }
}
