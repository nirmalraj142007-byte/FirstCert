package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.eval.NotFrozenException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Entry point of the firstcert command line. */
public final class Main {
  private static final Logger LOG = LoggerFactory.getLogger(Main.class);
  private static final AtomicBoolean SHUTDOWN_LOGGED = new AtomicBoolean();

  private Main() {}

  /** Runs the CLI; exits 2 on an unknown command. */
  public static void main(String[] args) {
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(() -> {
              if (SHUTDOWN_LOGGED.compareAndSet(false, true)) {
                LOG.info("shutdown");
              }
            }));
    String command = args.length == 0 ? "" : args[0];
    List<String> rest = Arrays.asList(args).subList(Math.min(1, args.length), args.length);
    try {
      switch (command) {
        case "version" -> System.out.println(versionLine());
        case "selfcheck" -> {
          Config config = Config.fromEnv(System.getenv());
          System.out.println(selfcheckJson(config));
        }
        case "logs" -> LogsCommand.run(rest, System.out);
        case "tail" -> TailCommand.run(rest, System.out);
        case "names" -> NamesCommand.run(rest, System.out);
        case "watchlist" -> WatchlistCommand.run(rest, System.out);
        case "index" -> IndexCommand.run(rest, System.out);
        case "match" -> MatchCommand.run(rest, System.out);
        case "replay" -> ReplayCommand.run(rest, System.out);
        case "job" -> JobCommand.run(rest, System.out);
        case "worker" -> WorkerCommand.run(rest);
        case "slice" -> SliceCommand.run(rest, System.out);
        case "fixtures" -> FixturesCommand.run(rest, System.out);
        case "fixture-server" -> FixtureLogServer.run(rest);
        case "digest" -> DigestCli.run(rest, System.out);
        case "audit" -> {
          if (!AuditCommand.run(rest, System.out)) {
            System.exit(1);
          }
        }
        case "save-result" -> SaveResultCommand.run(rest, System.in, System.out);
        case "tune" -> TuneCommand.run(rest, System.out);
        case "dataset" -> DatasetCommand.run(rest, System.out);
        case "eval" -> EvalCommand.run(rest, System.out);
        case "null-counts" -> NullCountsCommand.run(rest, System.out);
        case "freeze-message" -> FreezeCommand.run(rest, System.out);
        case "api" -> ApiCommand.run(rest);
        default -> throw new Args.UsageException("unknown command: " + command);
      }
    } catch (Args.UsageException e) {
      System.err.println(e.getMessage());
      System.err.println(USAGE);
      System.exit(2);
    } catch (NotFrozenException e) {
      System.err.println(e.getMessage());
      System.exit(NotFrozenException.EXIT_CODE);
    } catch (RuntimeException e) {
      LOG.error("{} failed", command, e);
      System.exit(1);
    }
  }

  private static final String USAGE =
      """
      usage: firstcert <command>
        version
        selfcheck
        logs candidates [--at 2027-03-19] [--log-list data/ct/log_list.json]
        logs growth [--minutes 60] [--interval-seconds 60] [--at 2027-03-19] [--logs a,b] \
      [--out results/raw/log_growth]
        logs range --log <name> --from <ISO> --to <ISO, exclusive>
        slice measure --log <a,b> --from <ISO> --to <ISO> [--tiles 20] [--threads 8]
        slice fetch --log <a,b> --from <ISO> --to <ISO> [--out build/tuning/slice] [--threads 8]
        fixtures fetch --log <name> --from <ISO> --to <ISO> [--out fixtures/slice/<name>] \
      [--threads 8]
        fixtures hash-tiles --log <name> --out <dir> --from-tile <n> --to-tile <n, exclusive>
        fixtures corrupt --from <tile>,<tile>,<tile> --out <dir>
        fixture-server --dir fixtures/slice [--port 8081] [--replace <dir>] [--fail-rate <0..1>] \
      [--latency-ms <n>] [--outage-after <s> --outage-for <s>] [--seed <n>]
        digest --job <id> [--save] [--reference results/raw/reference/<run_id>.json]
        audit --job <id> [--source http|fixtures [--fixtures-dir <dir>]] [--save]
        save-result --kind <kind> [--name <name>] < <JSON object>
        tail --once --log <name>
        tail --follow [--log sycamore2027h1] --minutes <m> --sink jdbc \
      [--index <file.fcix> | --watchlist <json>]
        names --tile <path> --first-index <n>
        watchlist build --tranco-id <ID> [--limit 200000] [--out data/watchlist/watchlist-v1.json]
        watchlist tiers [--watchlist data/watchlist/watchlist-v1.json] [--out eval/tiers]
        index build --watchlist <json> --out <dir> [--if-missing]
        match <name> [--index <file.fcix> | --watchlist data/watchlist/watchlist-v1.json]
        replay --source fixtures|http --log <name> --from-tile <a> --to-tile <b, exclusive> \
      [--sink stdout|jdbc [--reuse]] [--threads <n>] [--index <file.fcix> | --watchlist <json>]
        job create --log <a,b> --from <ISO> --to <ISO, exclusive> [--kind replay] \
      [--watchlist <json>]
        job create --log <a,b> --from-tile <n,n> --to-tile <n,n, exclusive> [--kind replay]
        job create --kind retrohunt --delta-brands <file> --log ... [--watchlist <json>]
        worker --job <id> [--source http|fixtures] [--threads <n>] \
      [--index <file.fcix> | --watchlist <json> [--delta-brands <file>]]
        tune [--slice build/tuning/slice] [--write-config] \
      [--feeds-public <data branch> --feeds-private <firstcert-feeds>]
        dataset names --slice <dir> --out <file>
        dataset listings --feeds-public <dir> --feeds-private <dir> --out <dir>
        dataset features --names <file> --listed <file> --positives <file> --out <file>
        dataset scores --names <file> --out <file> [--scorer <json>]
        dataset floor --slice <dir> --scorer <json> [--write-config]
        eval count --since <date> --until <ISO> --feeds-public <dir> --feeds-private <dir> \
      --openphish <file>
        null-counts --from <date> --to <date, inclusive> [--log <a,b>]
        freeze-message
        api [--watchlist data/watchlist/watchlist-v1.json]\
      """;

  static String version() {
    String version = Main.class.getPackage().getImplementationVersion();
    return version == null ? "dev" : version;
  }

  static String versionLine() {
    return "firstcert " + version() + " java " + Runtime.version();
  }

  static String selfcheckJson(Config config) {
    return "{\"status\":\"ok\",\"java\":\""
        + escape(Runtime.version().toString())
        + "\",\"env\":\""
        + escape(config.env())
        + "\"}";
  }

  private static String escape(String s) {
    return s.replace("\\", "\\\\").replace("\"", "\\\"");
  }
}
