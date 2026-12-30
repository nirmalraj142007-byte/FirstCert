package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.coord.Heartbeater;
import firstcert.app.coord.JobPlanner;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.db.JobStore.ReplayJob;
import firstcert.app.pipeline.Pipeline;
import firstcert.app.pipeline.ReplayWorker;
import firstcert.app.pipeline.RunStats;
import firstcert.app.pipeline.StdoutSink;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import firstcert.ct.FileTileSource;
import firstcert.ct.HttpTileSource;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code replay}: runs the pipeline over a range of full tiles. The alerts are printed as JSON
 * lines or, with {@code --sink jdbc}, stored as a new job. The totals go to the log on stderr. For
 * {@code --source fixtures}, log and range default to the saved tiles. With {@code --reuse}, a
 * replay job of the same range, watchlist and scorer configuration is used instead of a new one.
 */
final class ReplayCommand {
  private static final Logger LOG = LoggerFactory.getLogger(ReplayCommand.class);

  private static final String FIXTURES_DIR = "ct/src/test/resources/tiles";
  private static final String FIXTURES_LOG = "sycamore2027h1";
  private static final long FIXTURES_FROM = 7_600_365;
  private static final long FIXTURES_TO = 7_600_370;

  private ReplayCommand() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of("reuse"));
    String sourceName = a.required("source");
    boolean fixtures = sourceName.equals("fixtures");
    if (!fixtures && !sourceName.equals("http")) {
      throw new Args.UsageException("--source must be fixtures or http, got " + sourceName);
    }
    String sink = a.get("sink", "stdout");
    if (!sink.equals("stdout") && !sink.equals("jdbc")) {
      throw new Args.UsageException("--sink must be stdout or jdbc, got " + sink);
    }
    if (a.flag("reuse") && !sink.equals("jdbc")) {
      throw new Args.UsageException("--reuse needs --sink jdbc");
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
    Config config = Config.fromEnv(System.getenv());
    NameScorer scorer = JobSupport.scorer(a, index);
    Pipeline pipeline = new Pipeline(index, scorer, config.maxFetchPerLog(), threads);
    RunStats stats =
        sink.equals("stdout")
            ? pipeline.run(source, log, from, to, new StdoutSink(out, index.watchlist()))
            : replayJob(
                pipeline,
                source,
                log,
                from,
                to,
                JobSupport.provenance(a, index, scorer, config),
                config,
                a.flag("reuse"),
                out);
    if (stats == null) {
      return;
    }
    LOG.info(
        "replay done: log={} tiles={} entries={} rejected={} alerts={} millis={}",
        log.name(),
        to - from,
        stats.entries(),
        stats.rejected(),
        stats.alerts(),
        stats.millis());
  }

  /** Works on a job for the range until it is finished; null if an earlier run has done that. */
  private static @Nullable RunStats replayJob(
      Pipeline pipeline,
      TileSource source,
      LogInfo log,
      long from,
      long to,
      Provenance provenance,
      Config config,
      boolean reuse,
      PrintStream out) {
    try (Db db = Db.open(config, true)) {
      JobStore store = new JobStore(db);
      short logId = store.logId(log);
      List<LogRange> range =
          List.of(
              new LogRange(
                  logId,
                  Math.multiplyExact(from, (long) TileClient.FULL_WIDTH),
                  Math.multiplyExact(to, (long) TileClient.FULL_WIDTH)));
      Optional<ReplayJob> earlier = reuse ? store.findReplay(provenance, range) : Optional.empty();
      long job =
          earlier.isPresent()
              ? earlier.get().jobId()
              : JobPlanner.createReplayJob(db, provenance, range);
      out.println("job\t" + job);
      if (earlier.isPresent() && earlier.get().finished()) {
        LOG.info("job {} has replayed this range already, nothing to do", job);
        return null;
      }
      // An unfinished job goes on with the units that are open.
      try (Db heartbeats = Db.openForHeartbeats(config);
          Heartbeater heartbeater =
              new Heartbeater(
                  JobSupport.leases(heartbeats, config),
                  Duration.ofSeconds(config.heartbeatSeconds()))) {
        return new ReplayWorker(
                pipeline, store, JobSupport.leases(db, config), heartbeater, config.workerId())
            .run(job, source, Map.of(logId, log));
      }
    }
  }
}
