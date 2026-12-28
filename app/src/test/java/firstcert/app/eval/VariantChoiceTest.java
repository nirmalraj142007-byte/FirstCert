package firstcert.app.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;

import firstcert.app.eval.VariantChoice.Hits;
import firstcert.core.score.RankWeight;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VariantChoiceTest {
  private static final Hits V1 = new Hits(5, 2);

  private static RankWeight choose(Hits v0, Hits v2, int positives) {
    return VariantChoice.choose(
        Map.of(RankWeight.V0, v0, RankWeight.V1, V1, RankWeight.V2, v2), positives);
  }

  @Test
  void v1StaysWithoutThreeMorePositives() {
    assertEquals(RankWeight.V1, choose(new Hits(5, 2), new Hits(5, 2), 53));
    assertEquals(RankWeight.V1, choose(new Hits(7, 7), new Hits(7, 7), 53));
    assertEquals(RankWeight.V0, choose(new Hits(8, 2), new Hits(7, 7), 53));
    assertEquals(RankWeight.V2, choose(new Hits(7, 7), new Hits(8, 2), 53));
  }

  @Test
  void fewerOutsideCertPolskaDisqualifies() {
    assertEquals(RankWeight.V1, choose(new Hits(5, 2), new Hits(40, 1), 53));
    assertEquals(RankWeight.V0, choose(new Hits(8, 2), new Hits(40, 1), 53));
  }

  @Test
  void ofTwoTheOneWithMoreAndIfEqualV2() {
    assertEquals(RankWeight.V0, choose(new Hits(10, 2), new Hits(9, 9), 53));
    assertEquals(RankWeight.V2, choose(new Hits(9, 9), new Hits(10, 2), 53));
    assertEquals(RankWeight.V2, choose(new Hits(9, 9), new Hits(9, 2), 53));
  }

  @Test
  void noContestBelowThirtyPositives() {
    assertEquals(RankWeight.V1, choose(new Hits(20, 20), new Hits(20, 20), 29));
    assertEquals(RankWeight.V2, choose(new Hits(20, 20), new Hits(20, 20), 30));
  }
}
