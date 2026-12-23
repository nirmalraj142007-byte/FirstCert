package firstcert.app.cli;

import firstcert.core.watchlist.Watchlist;
import firstcert.core.watchlist.WatchlistBuilder;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** {@code watchlist build}: picks the brands from a Tranco list in data/tranco. */
final class WatchlistCommand {
  static final String DEFAULT_WATCHLIST = "data/watchlist/watchlist-v0.json";

  private WatchlistCommand() {}

  static void run(List<String> args, PrintStream out) {
    if (args.isEmpty() || !args.getFirst().equals("build")) {
      throw new Args.UsageException("expected 'watchlist build'");
    }
    Args a = Args.parse(args.subList(1, args.size()), Set.of());
    String id = a.required("tranco-id");
    int limit = a.integer("limit", 10_000);
    if (limit < 1 || limit > 200_000) {
      throw new Args.UsageException("--limit must be 1 to 200000, got " + limit);
    }
    Path json = Path.of(a.get("out", DEFAULT_WATCHLIST));
    Watchlist w =
        WatchlistBuilder.build(
            Path.of("data", "tranco", id + ".csv.gz"),
            id,
            limit,
            WatchlistBuilder.defaultStopwords());
    w.save(json);
    out.println("file\t" + json);
    out.println("brands\t" + w.brands().size());
    out.println("sha256\t" + HexFormat.of().formatHex(w.sha256()));
  }
}
