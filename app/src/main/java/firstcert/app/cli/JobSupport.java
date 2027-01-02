package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.coord.Heartbeater;
import firstcert.app.coord.LeaseRepository;
import firstcert.app.coord.Worker;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Job;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.detect.Detectors;
import firstcert.app.detect.Detectors.Detector;
import firstcert.app.fixtures.SavedLog;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.app.pipeline.LogAccess;
import firstcert.app.pipeline.Metrics;
import firstcert.app.pipeline.Pipeline;
import firstcert.app.pipeline.RunStats;
import firstcert.app.results.RunInfo;
import firstcert.app.retrohunt.AddedBrands;
import firstcert.core.score.NameScorer;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import firstcert.ct.FileTileSource;
import firstcert.ct.HttpTileSource;
import firstcert.ct.LogFiles;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Shared helpers for the subcommands that write jobs to the database. */
final class JobSupport {
  private static final Logger LOG = LoggerFactory.getLogger(JobSupport.class);

  private static final String FIXTURES_DIR = "ct/src/test/resources/tiles";
  static final String DEFAULT_SCORER = "config/scorer-v3.json";

  private static final Path TOP500 = Path.of("baselines/top500/top500-v1.txt");
  private static final Path DNSTWIST = Path.of("baselines/dnstwist/permutations-v1.txt.gz");

  private JobSupport() {}

  /**
   * What the job row says about the watchlist, the scorer and this process.
   *
   * @param indexFile null if the index is built in memory
   * @param detectors as {@link Detectors#of} reads them
   */
  static Provenance provenance(
      Watchlist watchlist,
      @Nullable String indexFile,
      NameScorer scorer,
      String detectors,
      Config config) {
    return new Provenance(
        watchlist,
        indexFile == null ? null : sha256(Path.of(indexFile)),
        HexFormat.of().parseHex(scorer.sha256()),
        RunInfo.create(config),
        detectors);
  }

  /** The brands of --delta-brands, which come after those of --watchlist. */
  static AddedBrands addedBrands(Args a) {
    Path json = Path.of(a.get("watchlist", WatchlistCommand.DEFAULT_WATCHLIST));
    Watchlist base = Watchlist.load(json);
    return AddedBrands.load(
        Path.of(a.required("delta-brands")), base, TrancoList.read(base.trancoFile(json)));
  }

  /** The scorer of --scorer. */
  static NameScorer scorer(Args a, Watchlist watchlist) {
    return NameScorer.load(Path.of(a.get("scorer", DEFAULT_SCORER)), watchlist);
  }

  /** What {@code --detectors} asks for: all, or names as {@link Detectors#of} reads them. */
  static String detectors(Args a) {
    String asked = a.get("detectors", "firstcert");
    String names = asked.equals("all") ? Detectors.ALL : asked;
    try {
      Detectors.check(names);
    } catch (IllegalArgumentException e) {
      throw new Args.UsageException("--detectors must be all, or " + e.getMessage());
    }
    return names;
  }

  /** The detectors with these names, with the lists in this repository. */
  static List<Detector> detectors(String names, CertificateMatcher matcher) {
    return Detectors.of(names, matcher, TOP500, DNSTWIST);
  }

  /**
   * Where the files of the logs come from.
   *
   * @param stopWaiting ends the waiting for a log that does not answer
   */
  record LogSource(TileSource tiles, LogFiles files, Runnable stopWaiting) {}

  /**
   * The logs themselves ({@code http}), or the copy of them at {@code FC_LOG_BASE_URL} if that is
   * set, or saved tiles ({@code fixtures}).
   */
  static LogSource logSource(Args a, String name) {
    return switch (name) {
      case "http" -> {
        URI base = Config.fromEnv(System.getenv()).logBaseUrl();
        TileClient client = CtSupport.tileClient();
        LogAccess access =
            new LogAccess(
                base == null
                    ? LogFiles.of(client)
                    : LogFiles.of(client, log -> log.readFrom(base.resolve(log.name() + "/"))));
        TileSource tiles =
            base == null ? new HttpTileSource(client) : HttpTileSource.at(client, base);
        yield new LogSource(access.tiles(tiles), access.files(), access::stopWaiting);
      }
      case "fixtures" -> {
        Path dir = Path.of(a.get("fixtures-dir", FIXTURES_DIR));
        yield new LogSource(new FileTileSource(dir), SavedLog.filesIn(dir), () -> {});
      }
      default -> throw new Args.UsageException("--source must be fixtures or http, got " + name);
    };
  }

  /** The logs of a job by their database id. */
  static Map<Short, LogInfo> logs(Args a, Job job) {
    List<LogInfo> all = CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST));
    Map<Short, LogInfo> logs = new HashMap<>();
    job.logs().forEach((id, name) -> logs.put(id, LogList.byName(all, name)));
    return logs;
  }

  /** Matching threads: --threads, or one per core. */
  static int threads(Args a) {
    int threads = a.integer("threads", Runtime.getRuntime().availableProcessors());
    if (threads < 1) {
      throw new Args.UsageException("--threads must be at least 1");
    }
    return threads;
  }

  /** The entries of full tiles, the end exclusive. */
  static LogRange entries(short logId, long fromTile, long toTile) {
    return new LogRange(
        logId,
        Math.multiplyExact(fromTile, (long) TileClient.FULL_WIDTH),
        Math.multiplyExact(toTile, (long) TileClient.FULL_WIDTH));
  }

  /** Works on a job until it is finished or the process is told to stop, and logs the totals. */
  static void work(
      Pipeline pipeline,
      Db db,
      Config config,
      long job,
      LogSource source,
      Map<Short, LogInfo> logs,
      GracefulStop stop) {
    JobStore store = new JobStore(db);
    try (Db heartbeats = Db.openForHeartbeats(config);
        Heartbeater heartbeater =
            new Heartbeater(
                leases(heartbeats, config), Duration.ofSeconds(config.heartbeatSeconds()))) {
      Worker worker =
          new Worker(
              pipeline,
              store,
              leases(db, config),
              heartbeater,
              config.workerId(),
              config.maxUnits());
      stop.onRequest(() -> {
        worker.stop(); // first, so that a request given up now is no failure
        source.stopWaiting().run();
      });
      RunStats stats = worker.run(job, source.tiles(), logs);
      LOG.atInfo()
          .addKeyValue("entries", stats.entries())
          .addKeyValue("rejected", stats.rejected())
          .addKeyValue("alerts", stats.alerts())
          .addKeyValue("bytes", stats.bytes())
          .addKeyValue("millis", stats.millis())
          .addKeyValue("fenced_commits", worker.fencedCommits())
          .addKeyValue("retries", Metrics.total("retries"))
          .addKeyValue("breaker_open_total", Metrics.total("breaker_open_total"))
          .log("job {} {}", job, store.finishJob(job) ? "is finished" : "is not finished yet");
    }
  }

  static LeaseRepository leases(Db db, Config config) {
    return new LeaseRepository(db, Duration.ofSeconds(config.leaseSeconds()));
  }

  static byte[] sha256(Path file) {
    // Not in one piece: the index of 200,000 brands has 160 MB.
    try (DigestInputStream in =
        new DigestInputStream(Files.newInputStream(file), MessageDigest.getInstance("SHA-256"))) {
      in.transferTo(OutputStream.nullOutputStream());
      return in.getMessageDigest().digest();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read index " + file, e);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 missing from the JDK", e);
    }
  }
}
