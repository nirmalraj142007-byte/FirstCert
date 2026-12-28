package firstcert.app.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.eval.DomainRanking.Place;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import java.util.List;
import org.junit.jupiter.api.Test;

class DomainRankingTest {
  private static AlertCandidate alert(String name, String registrable, double score) {
    return new AlertCandidate(
        "log",
        1,
        new byte[32],
        0,
        name,
        name,
        registrable,
        new Match(0, 0, 0, 1, MatchType.EXACT, 0),
        score);
  }

  @Test
  void theHashIsTheOneOfTheRules() {
    // printf 'firstcert-tie-break-v1:example.com' | sha256sum
    assertEquals(
        "4960d26cc23c31e502df843c406a2ab3983e02a9496de5d76eafea1b18d3d21a",
        DomainRanking.tieBreak("example.com"));
  }

  @Test
  void aDomainHasOnePlaceByItsBestScoreAndTiesGoByTheHash() {
    List<AlertCandidate> ranked =
        DomainRanking.rank(
            List.of(
                alert("a.low.com", "low.com", 0.7),
                alert("a.high.com", "high.com", 0.7),
                alert("b.high.com", "high.com", 1.2),
                alert("x.com", "x.com", 0.9),
                // Equal in the database's precision only.
                alert("y.com", "y.com", 0.9 + 1e-12),
                alert("z.com", "z.com", 0.9)));
    assertEquals("b.high.com", ranked.getFirst().name());
    assertEquals("low.com", ranked.getLast().registrable());
    List<String> tied = ranked.subList(1, 4).stream().map(AlertCandidate::registrable).toList();
    assertEquals(
        List.of("x.com", "y.com", "z.com").stream()
            .sorted((a, b) -> DomainRanking.tieBreak(a).compareTo(DomainRanking.tieBreak(b)))
            .toList(),
        tied);
  }

  @Test
  void aHigherScoreGoesBeforeAnyHash() {
    assertTrue(new Place(0.8f, "ff").compareTo(new Place(0.7f, "00")) < 0);
    assertTrue(new Place(0.8f, "0a").compareTo(new Place(0.8f, "a0")) < 0);
  }
}
