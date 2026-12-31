package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.pipeline.PipelineFixtures.CollectingSink;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.Scorer;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A lost index file can be replaced: its random keys do not show in the matches. */
class RebuiltIndexTest {
  @Test
  void anIndexWithOtherKeysGivesTheSameMatchesAndScores() {
    Path json = Path.of("../data/watchlist/watchlist-v0.json");
    Watchlist w = Watchlist.load(json);
    BrandIndex rebuilt = BrandIndex.build(w, TrancoList.read(w.trancoFile(json)));
    List<String> expected = alerts(PipelineFixtures.INDEX);
    assertTrue(expected.size() > 500, "only " + expected.size() + " alerts");
    assertEquals(expected, alerts(rebuilt));
  }

  private static List<String> alerts(BrandIndex index) {
    CollectingSink sink = new CollectingSink();
    new Pipeline(
            index,
            new Scorer(PipelineFixtures.UNTUNED, index.watchlist()),
            2,
            2,
            PipelineFixtures.SCOPE)
        .run(
            PipelineFixtures.TILE_FILES,
            PipelineFixtures.LOG,
            PipelineFixtures.FROM,
            PipelineFixtures.TO,
            sink);
    return sink.sorted();
  }
}
