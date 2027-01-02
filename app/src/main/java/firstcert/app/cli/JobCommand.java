package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.coord.JobPlanner;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Kind;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.pipeline.LogAccess;
import firstcert.core.score.NameScorer;
import firstcert.core.watchlist.Watchlist;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code job create}: stores a replay job for {@code worker} and prints its id. It covers one or
 * more logs, either from one tile to another, with one number for each log, or for one time range.
 * {@code --kind retrohunt --delta-brands <file>} looks only for brands added to the watchlist.
 * {@code --detectors all} runs the tools that FirstCert is compared with as well.
 *
 * <p>{@code job detectors --detectors all}: the names and floors that a job would have. {@code job
 * floors --job <id>}: whether each detector has stored enough domains of each day.
 */
final class JobCommand {
  private static final Logger LOG = LoggerFactory.getLogger(JobCommand.class);

  private JobCommand() {}

  /** Tiles of a log, the end exclusive. */
  record TileRange(LogInfo log, long from, long to) {}

  static void run(List<String> args, PrintStream out) {
    switch (args.isEmpty() ? "" : args.getFirst()) {
      case "create" -> create(args.subList(1, args.size()), out);
      case "floors" -> FloorCheck.run(args.subList(1, args.size()), out);
      case "detectors" ->
          out.println(JobSupport.detectors(Args.parse(args.subList(1, args.size()), Set.of())));
      default ->
          throw new Args.UsageException("job needs a subcommand: create | floors | detectors");
    }
  }

  private static void create(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of());
    Kind kind =
        switch (a.get("kind", "replay")) {
          case "replay" -> Kind.REPLAY;
          case "retrohunt" -> Kind.RETROHUNT;
          default ->
              throw new Args.UsageException(
                  "--kind must be replay or retrohunt, got " + a.get("kind"));
        };
    if ((kind == Kind.RETROHUNT) != (a.get("delta-brands") != null)) {
      throw new Args.UsageException("--kind retrohunt and --delta-brands belong together");
    }
    String detectors = JobSupport.detectors(a);
    if (kind == Kind.RETROHUNT && a.get("detectors") != null) {
      throw new Args.UsageException("a retro-hunt runs FirstCert alone, without --detectors");
    }
    List<TileRange> ranges = ranges(a);
    Config config = Config.fromEnv(System.getenv());
    Watchlist watchlist =
        kind == Kind.RETROHUNT
            ? JobSupport.addedBrands(a).all()
            : Watchlist.load(Path.of(a.get("watchlist", WatchlistCommand.DEFAULT_WATCHLIST)));
    NameScorer scorer = JobSupport.scorer(a, watchlist);
    Provenance provenance = JobSupport.provenance(watchlist, null, scorer, detectors, config);
    try (Db db = Db.open(config, true)) {
      JobStore store = new JobStore(db);
      List<LogRange> entries = new ArrayList<>();
      for (TileRange r : ranges) {
        entries.add(JobSupport.entries(store.logId(r.log()), r.from(), r.to()));
      }
      long job = JobPlanner.createJob(db, kind, provenance, entries);
      for (TileRange r : ranges) {
        LOG.info("job {}: tiles {} to {} of {}", job, r.from(), r.to(), r.log().name());
      }
      out.println("job\t" + job);
    }
  }

  /** By {@code --from-tile} and {@code --to-tile}, or else by {@code --from} and {@code --to}. */
  static List<TileRange> ranges(Args a) {
    List<LogInfo> all = CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST));
    List<LogInfo> logs = new ArrayList<>();
    for (String name : a.required("log").split(",", -1)) {
      LogInfo log = LogList.byName(all, name.trim());
      if (logs.contains(log)) {
        throw new Args.UsageException("--log names " + name.trim() + " twice");
      }
      logs.add(log);
    }
    boolean byTile = a.get("from-tile") != null || a.get("to-tile") != null;
    if (byTile && (a.get("from") != null || a.get("to") != null)) {
      throw new Args.UsageException("either --from-tile and --to-tile, or --from and --to");
    }
    List<TileRange> ranges = new ArrayList<>();
    if (byTile) {
      List<Long> from = a.indexes("from-tile", logs.size());
      List<Long> to = a.indexes("to-tile", logs.size());
      for (int i = 0; i < logs.size(); i++) {
        ranges.add(new TileRange(logs.get(i), from.get(i), to.get(i)));
      }
    } else {
      TileClient client = CtSupport.tileClient();
      LogAccess access = CtSupport.access(client);
      TileSource source = CtSupport.tiles(access, client);
      for (LogInfo log : logs) {
        CtSupport.EntryRange r = CtSupport.range(access, source, log, a);
        ranges.add(new TileRange(log, r.firstTile(), r.endTile()));
      }
    }
    for (TileRange r : ranges) {
      if (r.to() <= r.from()) {
        throw new Args.UsageException(
            "no tiles from " + r.from() + " to " + r.to() + " (exclusive) of " + r.log().name());
      }
    }
    return ranges;
  }
}
