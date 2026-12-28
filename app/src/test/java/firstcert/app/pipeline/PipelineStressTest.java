package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.pipeline.PipelineFixtures.CollectingSink;
import firstcert.ct.TileSource;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("stress")
class PipelineStressTest {
  private static final int RUNS = 20;

  @Test
  void outputDoesNotDependOnThreadsOrTiming() {
    Pipeline one = new Pipeline(PipelineFixtures.INDEX, PipelineFixtures.SCORER, 8, 1);
    Pipeline eight = new Pipeline(PipelineFixtures.INDEX, PipelineFixtures.SCORER, 8, 8);
    List<String> expected =
        run(one, PipelineFixtures.TILE_FILES, PipelineFixtures.FROM, PipelineFixtures.TO);
    assertFalse(expected.isEmpty());
    for (int i = 0; i < RUNS; i++) {
      for (Pipeline p : List.of(one, eight)) {
        assertEquals(
            expected,
            run(p, PipelineFixtures.TILE_FILES, PipelineFixtures.FROM, PipelineFixtures.TO));
      }
    }
    // Five tiles cannot fill the queue; a longer range with one slow worker does.
    long many = 60L * PipelineFixtures.TILES;
    assertEquals(
        run(one, PipelineFixtures.ENDLESS, 0, many), run(eight, PipelineFixtures.ENDLESS, 0, many));

    long max = Math.max(one.maxQueueSize(), eight.maxQueueSize());
    System.out.println(
        "max queue size: 1 thread " + one.maxQueueSize() + ", 8 threads " + eight.maxQueueSize());
    assertTrue(max <= Pipeline.QUEUE_TILES, "queue held " + max + " tiles");
  }

  private static List<String> run(Pipeline p, TileSource src, long from, long to) {
    CollectingSink sink = new CollectingSink();
    RunStats stats = p.run(src, PipelineFixtures.LOG, from, to, sink);
    assertEquals(256 * (to - from), stats.entries());
    assertEquals(0, stats.rejected());
    assertEquals(sink.alerts.size(), stats.alerts());
    return sink.sorted();
  }
}
