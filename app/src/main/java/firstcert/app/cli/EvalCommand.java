package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.eval.EvalCount;
import firstcert.app.eval.EvalCount.Total;
import firstcert.app.eval.EvalGuard;
import firstcert.app.eval.ListingTable;
import firstcert.app.results.ResultFiles;
import firstcert.app.results.RunInfo;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@code eval count}: how many domains the evaluation set can get, from checkouts of the feed
 * stores, which {@code scripts/eval_count.sh} brings up to date. Prints and saves totals only.
 */
final class EvalCommand {
  private EvalCommand() {}

  static void run(List<String> args, PrintStream out) {
    if (args.isEmpty() || !args.getFirst().equals("count")) {
      throw new Args.UsageException("eval needs a subcommand: count");
    }
    EvalGuard.requireFrozen();
    Args a = Args.parse(args.subList(1, args.size()), Set.of());
    Path json = Path.of(a.get("watchlist", WatchlistCommand.DEFAULT_WATCHLIST));
    EvalCount count;
    try {
      Path table = Files.createTempFile("listings", ".tsv"); // restricted: gone at the end
      try {
        ListingTable.write(
            Path.of(a.required("feeds-public")),
            Path.of(a.required("feeds-private")),
            Path.of(a.required("openphish")),
            TrancoList.read(Watchlist.load(json).trancoFile(json)),
            table);
        count = EvalCount.of(table, CtSupport.time(a, "since"), CtSupport.time(a, "until"));
      } finally {
        Files.delete(table);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot count the listings", e);
    }
    RunInfo run = RunInfo.create(Config.fromEnv(System.getenv()));
    Path dir = Path.of(a.get("out", ResultFiles.RAW.resolve("eval_count").toString()));
    out.printf(Locale.ROOT, "since\t%s%nuntil\t%s%n", count.since(), count.until());
    out.printf(Locale.ROOT, "days\t%.2f%n", count.days());
    line(out, "main group", count.main(), count.days());
    line(out, "CERT Polska alone", count.certPolskaOnly(), count.days());
    count.byFeed().forEach((feed, total) -> line(out, feed.name(), total, count.days()));
    out.println("saved\t" + ResultFiles.write(dir, run.runId() + ".json", run, count.toJson()));
  }

  private static void line(PrintStream out, String name, Total t, double days) {
    out.printf(
        Locale.ROOT,
        "%s\town %d, hosting %d; a day: own %.0f, hosting %.0f%n",
        name,
        t.own(),
        t.hosting(),
        t.own() / days,
        t.hosting() / days);
  }
}
