package firstcert.app.cli;

import firstcert.app.cli.JobSupport.LogSource;
import firstcert.app.config.Config;
import firstcert.app.coord.JobPlanner;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.db.JobStore.ReplayJob;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.app.pipeline.Pipeline;
import firstcert.app.pipeline.RunStats;
import firstcert.app.pipeline.StdoutSink;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

  private static final String FIXTURES_LOG = "sycamore2027h1";
  private static final long FIXTURES_FROM = 7_600_365;
  private static final long FIXTURES_TO = 7_600_370;

  private ReplayCommand() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of("reuse"));
    String sourceName = a.required("source");
    boolean fixtures = sourceName.equals("fixtures");
    LogSource source = JobSupport.logSource(a, sourceName);
    String sink = a.get("sink", "stdout");
    if (!sink.equals("stdout") && !sink.equals("jdbc")) {
      throw new Args.UsageException("--sink must be stdout or jdbc, got " + sink);
    }
    if (a.flag("reuse") && !sink.equals("jdbc")) {
      throw new Args.UsageException("--reuse needs --sink jdbc");
    }
    if (a.get("detectors") != null && !sink.equals("jdbc")) {
      throw new Args.UsageException("--detectors needs --sink jdbc");
    }
    String logName = fixtures ? a.get("log", FIXTURES_LOG) : a.required("log");
    long from = fixtures ? a.index("from-tile", FIXTURES_FROM) : a.index("from-tile");
    long to = fixtures ? a.index("to-tile", FIXTURES_TO) : a.index("to-tile");
    if (to <= from) {
      throw new Args.UsageException("--to-tile is exclusive and must be above --from-tile");
    }
    int threads = JobSupport.threads(a);
    LogInfo log =
        LogList.byName(
            CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST)), logName);
    if (sink.equals("jdbc")) {
      GracefulStop.run(stop -> replayJob(a, source, log, from, to, threads, out, stop));
      return;
    }
    Config config = Config.fromEnv(System.getenv());
    BrandIndex index = MatchCommand.index(a);
    Pipeline pipeline =
        new Pipeline(
            index,
            JobSupport.scorer(a, index.watchlist()),
            config.maxFetchPerLog(),
            threads,
            config.scope());
    RunStats stats =
        pipeline.run(source.tiles(), log, from, to, new StdoutSink(out, index.watchlist()));
    LOG.info(
        "replay done: log={} tiles={} entries={} rejected={} alerts={} millis={}",
        log.name(),
        to - from,
        stats.entries(),
        stats.rejected(),
        stats.alerts(),
        stats.millis());
  }

  /** Works on a job for the range until it is finished; an earlier run may have done that. */
  private static void replayJob(
      Args a,
      LogSource source,
      LogInfo log,
      long from,
      long to,
      int threads,
      PrintStream out,
      GracefulStop stop) {
    Config config = Config.fromEnv(System.getenv());
    BrandIndex index = MatchCommand.index(a);
    NameScorer scorer = JobSupport.scorer(a, index.watchlist());
    String detectors = JobSupport.detectors(a);
    Pipeline pipeline =
        new Pipeline(
            JobSupport.detectors(detectors, new CertificateMatcher(index, scorer)),
            config.maxFetchPerLog(),
            threads,
            config.scope());
    Provenance provenance =
        JobSupport.provenance(index.watchlist(), a.get("index"), scorer, detectors, config);
    try (Db db = Db.open(config, true)) {
      JobStore store = new JobStore(db);
      short logId = store.logId(log);
      List<LogRange> range = List.of(JobSupport.entries(logId, from, to));
      Optional<ReplayJob> earlier =
          a.flag("reuse") ? store.findReplay(provenance, range) : Optional.empty();
      long job =
          earlier.isPresent()
              ? earlier.get().jobId()
              : JobPlanner.createReplayJob(db, provenance, range);
      out.println("job\t" + job);
      if (earlier.isPresent() && earlier.get().finished()) {
        LOG.info("job {} has replayed this range already, nothing to do", job);
        return;
      }
      // An unfinished job goes on with the units that are open.
      JobSupport.work(pipeline, db, config, job, source, Map.of(logId, log), stop);
    }
  }
}
