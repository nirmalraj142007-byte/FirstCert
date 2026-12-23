package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.pipeline.Pipeline;
import firstcert.app.pipeline.RunStats;
import firstcert.app.pipeline.StdoutSink;
import firstcert.core.match.BrandIndex;
import firstcert.ct.FileTileSource;
import firstcert.ct.HttpTileSource;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileSource;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code replay}: runs the pipeline over a range of full tiles and prints the alerts as JSON lines.
 * The totals go to the log on stderr. For {@code --source fixtures}, log and range default to the
 * saved tiles.
 */
final class ReplayCommand {
  private static final Logger LOG = LoggerFactory.getLogger(ReplayCommand.class);

  private static final String FIXTURES_DIR = "ct/src/test/resources/tiles";
  private static final String FIXTURES_LOG = "sycamore2027h1";
  private static final long FIXTURES_FROM = 7_600_365;
  private static final long FIXTURES_TO = 7_600_370;

  private ReplayCommand() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of());
    String sourceName = a.required("source");
    boolean fixtures = sourceName.equals("fixtures");
    if (!fixtures && !sourceName.equals("http")) {
      throw new Args.UsageException("--source must be fixtures or http, got " + sourceName);
    }
    if (!a.get("sink", "stdout").equals("stdout")) {
      throw new Args.UsageException("only --sink stdout exists so far");
    }
    String logName = fixtures ? a.get("log", FIXTURES_LOG) : a.required("log");
    long from = fixtures ? a.index("from-tile", FIXTURES_FROM) : a.index("from-tile");
    long to = fixtures ? a.index("to-tile", FIXTURES_TO) : a.index("to-tile");
    if (to <= from) {
      throw new Args.UsageException("--to-tile is exclusive and must be above --from-tile");
    }
    int threads = a.integer("threads", Runtime.getRuntime().availableProcessors());
    if (threads < 1) {
      throw new Args.UsageException("--threads must be at least 1");
    }

    LogInfo log =
        LogList.byName(
            CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST)), logName);
    TileSource source =
        fixtures
            ? new FileTileSource(Path.of(a.get("fixtures-dir", FIXTURES_DIR)))
            : new HttpTileSource(CtSupport.tileClient());
    BrandIndex index = MatchCommand.index(a);
    int maxFetch = Config.fromEnv(System.getenv()).maxFetchPerLog();
    RunStats stats =
        new Pipeline(index, maxFetch, threads)
            .run(source, log, from, to, new StdoutSink(out, index.watchlist()));
    LOG.info(
        "replay done: log={} tiles={} entries={} rejected={} alerts={} millis={}",
        log.name(),
        to - from,
        stats.entries(),
        stats.rejected(),
        stats.alerts(),
        stats.millis());
  }
}
