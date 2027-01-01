package firstcert.app.pipeline;

import firstcert.app.config.Config;
import firstcert.app.coord.UnitScope;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.RankWeight;
import firstcert.core.score.Scorer;
import firstcert.core.score.ScorerConfig;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import firstcert.ct.FileTileSource;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogEntry;
import firstcert.ct.LogFiles;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileNotFoundException;
import firstcert.ct.TileSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/** The committed watchlist, log list and tiles. Paths are relative to the app module. */
public final class PipelineFixtures {
  public static final Path ROOT = Path.of("../ct/src/test/resources/tiles");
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

  /** Any number of real tiles: tile n is one of the five saved ones, moved to its place. */
  public static final TileSource ENDLESS =
      (log, tile, width) -> {
        long saved = FROM + tile % TILES;
        return moved(TILE_FILES.fetch(log, saved, width), tile - saved, false);
      };

  /**
   * Like {@link #ENDLESS}, but every entry has a leaf hash of its own, as in a real log. So a tile
   * that is lost or stored twice shows in the alerts.
   */
  public static final TileSource DISTINCT =
      (log, tile, width) -> {
        long saved = FROM + tile % TILES;
        return moved(TILE_FILES.fetch(log, saved, width), tile - saved, true);
      };

  /** The entries of a tile as if they were in another one, this many tiles later in the log. */
  public static DecodedTile moved(DecodedTile d, long tiles, boolean newLeafHashes) {
    List<LogEntry> entries = new ArrayList<>();
    for (LogEntry e : d.entries()) {
      long index = e.index() + tiles * 256;
      byte[] leaf = e.leafHash();
      if (newLeafHashes) {
        leaf = leaf.clone();
        ByteBuffer.wrap(leaf).putLong(index);
      }
      entries.add(
          new LogEntry(
              index,
              e.timestampMillis(),
              e.type(),
              e.certOrTbsDer(),
              e.issuerKeyHash(),
              e.chainFingerprints(),
              leaf));
    }
    return new DecodedTile(entries, d.rejected(), d.bytes());
  }

  /** From {@code FC_SCOPE}, so that the same tests can run with either implementation. */
  public static final UnitScope.Kind SCOPE = Config.fromEnv(System.getenv()).scope();

  private PipelineFixtures() {}

  /** A pipeline of its own for the committed watchlist. */
  public static Pipeline pipeline(int maxFetchPerLog, int threads) {
    return new Pipeline(INDEX, SCORER, maxFetchPerLog, threads, SCOPE);
  }

  /** The layer in front of a log with other waiting times. It knows no checkpoint. */
  public static LogAccess access(Duration open, Duration patience) {
    return new LogAccess(
        (log, path) -> {
          throw new TileNotFoundException(path);
        },
        Ticker.SYSTEM,
        LogAccess.THREAD_LOCAL_RANDOM,
        new SimpleMeterRegistry(),
        new LogAccess.Times(open, patience));
  }

  /** The layer in front of a log, with new attempts at once. */
  public static LogAccess eager(LogFiles files) {
    return new LogAccess(
        files, Ticker.SYSTEM, () -> 0, new SimpleMeterRegistry(), LogAccess.Times.NORMAL);
  }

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
