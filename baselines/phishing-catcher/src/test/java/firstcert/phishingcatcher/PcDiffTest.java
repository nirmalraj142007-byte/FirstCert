// SPDX-License-Identifier: GPL-3.0-only
package firstcert.phishingcatcher;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The port against scores that the original Python code gave; scripts/pc_diff.py wrote them. */
class PcDiffTest {
  private final PhishingCatcherScorer scorer = new PhishingCatcherScorer();

  /** A domain and the original's score, empty where the original raised an error. */
  private record Expected(String domain, String score) {}

  // Test working directory is baselines/phishing-catcher.
  private static List<Expected> read(String file) throws IOException {
    List<Expected> rows = new ArrayList<>();
    List<String> lines = Files.readAllLines(Path.of(file));
    assertEquals("domain,score", lines.getFirst());
    for (String line : lines.subList(1, lines.size())) {
      int comma = line.lastIndexOf(',');
      rows.add(new Expected(line.substring(0, comma), line.substring(comma + 1)));
    }
    return rows;
  }

  private void assertSameScores(List<Expected> rows) {
    List<String> differences = new ArrayList<>();
    for (Expected e : rows) {
      int score = scorer.score(e.domain());
      if (!e.score().equals(Integer.toString(score))) {
        differences.add(e.domain() + ": original " + e.score() + ", port " + score);
      }
    }
    assertTrue(
        differences.isEmpty(),
        () ->
            differences.size()
                + " of "
                + rows.size()
                + " scores differ, the first 20:\n"
                + String.join("\n", differences.subList(0, Math.min(20, differences.size()))));
  }

  @Test
  void scoresOfTheThousandDomainsEqualTheOriginal() throws IOException {
    List<Expected> rows = read("expected_scores.csv");
    assertEquals(1_000, rows.size());
    assertSameScores(rows);
  }

  @Test
  void scoresOfTheEdgeCasesEqualTheOriginal() throws IOException {
    List<Expected> rows = read("expected_edges.csv");
    assertSameScores(rows.stream().filter(e -> !e.score().isEmpty()).toList());
  }

  @Test
  void scoresNamesOnWhichTheOriginalRaisesAnError() throws IOException {
    List<Expected> raised =
        read("expected_edges.csv").stream().filter(e -> e.score().isEmpty()).toList();
    assertEquals(3, raised.size());
    raised.forEach(e -> assertDoesNotThrow(() -> scorer.score(e.domain()), e.domain()));
  }
}
