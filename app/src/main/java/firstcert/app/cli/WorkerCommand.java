package firstcert.app.cli;

import firstcert.app.cli.JobSupport.LogSource;
import firstcert.app.config.Config;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Job;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.app.pipeline.Pipeline;
import firstcert.app.retrohunt.AddedBrands;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import firstcert.core.watchlist.Watchlist;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * {@code worker}: works on a job of {@code job create} until it is finished. Any number of these
 * can share a job, which also says what detectors to run. SIGTERM ends it in order.
 */
final class WorkerCommand {
  private WorkerCommand() {}

  static void run(List<String> args) {
    Args a = Args.parse(args, Set.of());
    long jobId = a.index("job");
    LogSource source = JobSupport.logSource(a, a.get("source", "http"));
    int threads = JobSupport.threads(a);
    GracefulStop.run(stop -> {
      Config config = Config.fromEnv(System.getenv());
      try (HeapLog _ = new HeapLog(config.heapLogSeconds());
          Db db = Db.open(config, true)) {
        JobStore store = new JobStore(db);
        Job job =
            store
                .job(jobId)
                .orElseThrow(() -> new IllegalArgumentException("there is no job " + jobId));
        CertificateMatcher matcher = matcher(a, jobId, job);
        Pipeline pipeline =
            new Pipeline(
                JobSupport.detectors(job.detectors(), matcher),
                config.maxFetchPerLog(),
                threads,
                config.scope());
        JobSupport.work(pipeline, db, config, jobId, source, JobSupport.logs(a, job), stop);
      }
    });
  }

  /** The whole watchlist for a replay, only the added brands for a retro-hunt. */
  private static CertificateMatcher matcher(Args a, long jobId, Job job) {
    boolean added = a.get("delta-brands") != null;
    switch (job.kind()) {
      case REPLAY -> {
        if (added) {
          throw new Args.UsageException("job " + jobId + " is a replay, without --delta-brands");
        }
        BrandIndex index = MatchCommand.index(a);
        NameScorer scorer = JobSupport.scorer(a, index.watchlist());
        requireSame(job, index.watchlist(), scorer);
        return new CertificateMatcher(index, scorer);
      }
      case RETROHUNT -> {
        if (!added || a.get("index") != null) {
          throw new Args.UsageException(
              "job " + jobId + " is a retro-hunt: it needs --delta-brands and no --index");
        }
        AddedBrands brands = JobSupport.addedBrands(a);
        NameScorer scorer = JobSupport.scorer(a, brands.added());
        requireSame(job, brands.all(), scorer);
        return CertificateMatcher.ofAddedBrands(brands.buildIndex(), scorer, brands.firstId());
      }
      case LIVE -> throw new IllegalArgumentException("job " + jobId + " belongs to a tail");
    }
    throw new IllegalStateException("unknown kind of job " + jobId);
  }

  /** Alerts of two watchlists or scorers in one job could not be compared with anything. */
  private static void requireSame(Job job, Watchlist watchlist, NameScorer scorer) {
    if (!Arrays.equals(job.watchlistSha(), watchlist.sha256())) {
      throw new IllegalArgumentException("the job was created with another watchlist");
    }
    if (!Arrays.equals(job.scorerSha(), HexFormat.of().parseHex(scorer.sha256()))) {
      throw new IllegalArgumentException("the job was created with another scorer configuration");
    }
  }
}
