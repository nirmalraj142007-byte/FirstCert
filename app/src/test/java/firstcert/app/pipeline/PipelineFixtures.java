package firstcert.app.pipeline;

import firstcert.core.match.BrandIndex;
import firstcert.core.score.RankWeight;
import firstcert.core.score.Scorer;
import firstcert.core.score.ScorerConfig;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import firstcert.ct.FileTileSource;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/** The committed watchlist, log list and tiles. Paths are relative to the app module. */
public final class PipelineFixtures {
  static final Path ROOT = Path.of("../ct/src/test/resources/tiles");
  public static final long FROM = 7_600_365;
  public static final long TO = 7_600_370;
  static final int TILES = (int) (TO - FROM);

  public static final LogInfo LOG = LogList.byName(logList(), "sycamore2027h1");
  public static final BrandIndex INDEX = index();

  /** With the values from before tuning, so that no test depends on its result. */
  public static final ScorerConfig UNTUNED =
      ScorerConfig.load(Path.of("../config/scorer-v1.json"))
          .withTuning(RankWeight.V0, Map.of(), Set.of(), 6, 0.1);

  public static final Scorer SCORER = new Scorer(UNTUNED, INDEX.watchlist());
  public static final TileSource TILE_FILES = new FileTileSource(ROOT);

  /** Any number of real tiles: tile n is one of the five saved ones. */
  static final TileSource ENDLESS =
      (log, tile, width) -> TILE_FILES.fetch(log, FROM + tile % TILES, width);

  private PipelineFixtures() {}

  /** Collects alerts as comparable text; the record itself compares the leaf hash by identity. */
  static final class CollectingSink implements AlertSink {
    final ConcurrentLinkedQueue<AlertCandidate> alerts = new ConcurrentLinkedQueue<>();

    @Override
    public void accept(TileResult tile) {
      alerts.addAll(tile.alerts());
    }

    List<String> sorted() {
      return alerts.stream().sorted(AlertCandidate.ORDER).map(PipelineFixtures::text).toList();
    }
  }

  static String text(AlertCandidate a) {
    return String.join(
        " ",
        a.log(),
        Long.toString(a.entryIndex()),
        HexFormat.of().formatHex(a.leafHash()),
        Long.toString(a.ctTimeMillis()),
        a.name(),
        a.registrable(),
        a.requireMatch().toString(),
        Double.toString(a.score()));
  }

  private static BrandIndex index() {
    Path json = Path.of("../data/watchlist/watchlist-v0.json");
    Watchlist w = Watchlist.load(json);
    return BrandIndex.build(w, TrancoList.read(w.trancoFile(json)));
  }

  private static List<LogInfo> logList() {
    try (InputStream in = Files.newInputStream(Path.of("../data/ct/log_list.json"))) {
      return LogList.parse(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
