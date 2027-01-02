package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.pipeline.LiveTail;
import firstcert.app.pipeline.LogAccess;
import firstcert.app.pipeline.Pipeline;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogEntry;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import java.io.PrintStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code tail --once} prints the newest full data tile of a log, one line per entry. {@code tail
 * --follow --minutes <m> --sink jdbc} stores the alerts of new tiles as a live job.
 */
final class TailCommand {
  private static final Logger LOG = LoggerFactory.getLogger(TailCommand.class);

  /** The first of the two logs chosen in docs/logs.md. */
  private static final String DEFAULT_LOG = "sycamore2027h1";

  private TailCommand() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of("once", "follow"));
    if (a.flag("once") == a.flag("follow")) {
      throw new Args.UsageException("tail needs either --once or --follow");
    }
    if (a.flag("follow")) {
      follow(a, out);
    } else {
      once(a, out);
    }
  }

  private static LogInfo log(Args a, String name) {
    return LogList.byName(
        CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST)), name);
  }

  private static void follow(Args a, PrintStream out) {
    int minutes = a.integer("minutes", 0);
    if (minutes < 1) {
      throw new Args.UsageException("--follow needs --minutes, at least 1");
    }
    if (!a.required("sink").equals("jdbc")) {
      throw new Args.UsageException("--follow needs --sink jdbc");
    }
    LogInfo log = log(a, a.get("log", DEFAULT_LOG));
    TileClient client = CtSupport.tileClient();
    LogAccess access = CtSupport.access(client);
    Config config = Config.fromEnv(System.getenv());
    BrandIndex index = MatchCommand.index(a);
    NameScorer scorer = JobSupport.scorer(a, index.watchlist());
    Pipeline pipeline =
        new Pipeline(
            index,
            scorer,
            config.maxFetchPerLog(),
            Runtime.getRuntime().availableProcessors(),
            config.scope());
    try (Db db = Db.open(config, true)) {
      LiveTail.Summary s =
          new LiveTail(
                  pipeline,
                  new JobStore(db),
                  JobSupport.leases(db, config),
                  CtSupport.tiles(access, client),
                  access.files()::checkpoint,
                  log,
                  JobSupport.provenance(
                      index.watchlist(), a.get("index"), scorer, "firstcert", config))
              .run(Duration.ofMinutes(minutes));
      out.println("job\t" + s.jobId());
      out.println("units\t" + s.units());
      out.println("entries\t" + s.entries());
      out.println("tree_size_start\t" + s.firstTreeSize());
      out.println("tree_size_end\t" + s.lastTreeSize());
      out.println("last_saved_entry\t" + (s.savedUpto() - 1));
      out.println("lag\t" + s.lag());
      out.println("max_lag\t" + s.maxLag());
    }
  }

  private static void once(Args a, PrintStream out) {
    LogInfo log = log(a, a.required("log"));
    TileClient client = CtSupport.tileClient();
    LogAccess access = CtSupport.access(client);
    long fullTiles = access.files().checkpoint(log).treeSize() / TileClient.FULL_WIDTH;
    if (fullTiles == 0) {
      throw new IllegalStateException(log.name() + " has no full tile yet");
    }
    long tile = fullTiles - 1;
    DecodedTile d = CtSupport.tiles(access, client).fetch(log, tile, TileClient.FULL_WIDTH);
    for (LogEntry e : d.entries()) {
      out.println(
          e.index() + "\t" + Instant.ofEpochMilli(e.timestampMillis()) + "\t" + e.type().name());
    }
    if (!d.rejected().isEmpty()) {
      LOG.warn("tile {} of {}: rejected {}", tile, log.name(), d.rejected());
    }
  }
}
