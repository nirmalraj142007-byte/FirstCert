package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Job;
import firstcert.app.pipeline.Pipeline;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileSource;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code worker}: works on a job of {@code job create} until it is finished. Any number of these
 * can share a job. SIGTERM ends it in order.
 */
final class WorkerCommand {
  private WorkerCommand() {}

  static void run(List<String> args) {
    Args a = Args.parse(args, Set.of());
    long jobId = a.index("job");
    TileSource source = JobSupport.tileSource(a, a.get("source", "http"));
    int threads = JobSupport.threads(a);
    GracefulStop.run(stop -> {
      Config config = Config.fromEnv(System.getenv());
      try (Db db = Db.open(config, true)) {
        JobStore store = new JobStore(db);
        Job job =
            store
                .job(jobId)
                .orElseThrow(() -> new IllegalArgumentException("there is no job " + jobId));
        if (job.kind() != JobStore.Kind.REPLAY) {
          throw new IllegalArgumentException("job " + jobId + " is not a replay");
        }
        BrandIndex index = MatchCommand.index(a);
        NameScorer scorer = JobSupport.scorer(a, index.watchlist());
        requireSame(job, index, scorer);
        List<LogInfo> all = CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST));
        Map<Short, LogInfo> logs = new HashMap<>();
        job.logs().forEach((id, name) -> logs.put(id, LogList.byName(all, name)));
        Pipeline pipeline =
            new Pipeline(index, scorer, config.maxFetchPerLog(), threads, config.scope());
        JobSupport.work(pipeline, db, config, jobId, source, logs, stop);
      }
    });
  }

  /** Alerts of two watchlists or scorers in one job could not be compared with anything. */
  private static void requireSame(Job job, BrandIndex index, NameScorer scorer) {
    if (!Arrays.equals(job.watchlistSha(), index.watchlist().sha256())) {
      throw new IllegalArgumentException("the job was created with another watchlist");
    }
    if (!Arrays.equals(job.scorerSha(), HexFormat.of().parseHex(scorer.sha256()))) {
      throw new IllegalArgumentException("the job was created with another scorer configuration");
    }
  }
}
