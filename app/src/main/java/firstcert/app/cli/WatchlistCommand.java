package firstcert.app.cli;

import firstcert.app.eval.Tiers;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import firstcert.core.watchlist.WatchlistBuilder;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code watchlist build} picks the brands from a Tranco list in data/tranco. {@code watchlist
 * tiers} writes the ids of its best-ranked brands, see {@link Tiers}.
 */
final class WatchlistCommand {
  static final String DEFAULT_WATCHLIST = "data/watchlist/watchlist-v1.json";

  /** The committed Tranco list, of 2026-12-09. */
  private static final String DEFAULT_TRANCO_ID = "382KL";

  private static final Logger LOG = LoggerFactory.getLogger(WatchlistCommand.class);

  private WatchlistCommand() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args.isEmpty() ? args : args.subList(1, args.size()), Set.of());
    switch (args.isEmpty() ? "" : args.getFirst()) {
      case "build" -> build(a, out);
      case "tiers" -> tiers(a, out);
      default -> throw new Args.UsageException("watchlist needs a subcommand: build | tiers");
    }
  }

  private static void tiers(Args a, PrintStream out) {
    Watchlist w = Watchlist.load(Path.of(a.get("watchlist", DEFAULT_WATCHLIST)));
    try {
      for (Path file : Tiers.write(w, Path.of(a.get("out", "eval/tiers")))) {
        out.println("file\t" + file);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the tiers", e);
    }
  }

  private static void build(Args a, PrintStream out) {
    String id = a.get("tranco-id", DEFAULT_TRANCO_ID);
    int limit = a.integer("limit", 200_000);
    if (limit < 1 || limit > 200_000) {
      throw new Args.UsageException("--limit must be 1 to 200000, got " + limit);
    }
    Path json = Path.of(a.get("out", DEFAULT_WATCHLIST));
    long start = System.nanoTime();
    Watchlist w =
        WatchlistBuilder.build(
            Path.of("data", "tranco", id + ".csv.gz"),
            id,
            limit,
            WatchlistBuilder.defaultStopwords());
    // From tier (the number of best-ranked brands it ends at) to how many brands have it.
    Map<Integer, Long> tiers =
        w.brands().stream()
            .collect(Collectors.groupingBy(Brand::tier, TreeMap::new, Collectors.counting()));
    LOG.info(
        "watchlist built: brands={} build_ms={} tiers={}",
        w.brands().size(),
        (System.nanoTime() - start) / 1_000_000,
        tiers);
    w.save(json);
    out.println("file\t" + json);
    out.println("brands\t" + w.brands().size());
    out.println("sha256\t" + HexFormat.of().formatHex(w.sha256()));
  }
}
