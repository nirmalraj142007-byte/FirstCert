package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertEquals;

import firstcert.core.match.MatchCases.Edit;
import firstcert.core.oracle.BruteForceOracle;
import java.nio.charset.StandardCharsets;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.CharRange;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import net.jqwik.api.constraints.StringLength;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.statistics.StatisticsReport;

/** The banded distance against the full table of the oracle, which it shares no code with. */
class BandedDlProperties {
  @Property
  void unrelatedStrings(
      @ForAll @CharRange(from = 'a', to = 'd') @StringLength(max = 30) String a,
      @ForAll @CharRange(from = 'a', to = 'd') @StringLength(max = 30) String b,
      @ForAll @IntRange(max = 2) int k) {
    assertBandedEqualsFull(a, b, k);
  }

  @Property
  @StatisticsReport(StatisticsReport.StatisticsReportMode.OFF)
  void aFewEditsApart(
      @ForAll @CharRange(from = 'a', to = 'd') @StringLength(max = 30) String a,
      @ForAll("edits") @Size(max = 4) List<Edit> edits,
      @ForAll @IntRange(max = 2) int k) {
    String b = Edit.applyAll(edits, a);
    assertBandedEqualsFull(a, b, k);
    assertBandedEqualsFull(b, a, k);
    int distance = BruteForceOracle.distance(a, b);
    for (int d : new int[] {0, 1, 2, 3}) {
      Statistics.label("distance " + d)
          .collect(distance == d)
          .coverage(s -> s.check(true).percentage(p -> p > 5));
    }
  }

  @Example
  void aPieceIsNotEditedTwice() {
    // Unrestricted Damerau-Levenshtein would give 2: ca, ac, abc.
    assertEquals(3, distance("ca", "abc", 3));
    assertEquals(1, distance("googel", "google", 1));
    assertEquals(2, distance("googel", "gogole", 3));
    assertEquals(0, distance("", "", 0));
    assertEquals(1, distance("a", "b", 0));
    assertEquals(9, distance("abcdefghi", "", 9)); // needs larger scratch rows
  }

  private static void assertBandedEqualsFull(String a, String b, int k) {
    int expected = Math.min(BruteForceOracle.distance(a, b), k + 1);
    assertEquals(expected, distance(a, b, k), () -> a + " " + b + " k=" + k);
  }

  /** With other bytes around both strings, which must not count. */
  private static int distance(String a, String b, int k) {
    byte[] x = ("abcd" + a + "dcba").getBytes(StandardCharsets.US_ASCII);
    byte[] y = ("ab" + b + "abcd").getBytes(StandardCharsets.US_ASCII);
    return BandedDamerauLevenshtein.distanceAtMost(x, 4, a.length(), y, 2, b.length(), k);
  }

  @Provide
  Arbitrary<List<Edit>> edits() {
    return MatchCases.edit(Arbitraries.chars().range('a', 'd')).list();
  }
}
