package firstcert.app.cli;

import firstcert.app.eval.DomainScores;
import firstcert.app.eval.FeatureFile;
import firstcert.app.eval.FloorRule;
import firstcert.app.eval.ListingTable;
import firstcert.app.eval.Listings;
import firstcert.app.eval.PieceFile;
import firstcert.app.eval.SliceDomains;
import firstcert.app.eval.SliceNames;
import firstcert.app.eval.StoredDomains;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.FeatureExtractor;
import firstcert.core.score.PieceFeatures;
import firstcert.core.score.ScorerConfig;
import firstcert.core.score.WeightConfig;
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
 * {@code dataset}: the files that scorers v2 and v3 are trained with and that the detectors are
 * compared with (docs/DECISIONS.md, amendments 3 and 4). They hold domains of restricted feeds:
 * keep them under {@code build/}, never publish them. Only totals are printed.
 */
final class DatasetCommand {
  /** Six hours of both logs have about 5 million different names. */
  private static final int NAMES = 1 << 25;

  private DatasetCommand() {}

  static void run(List<String> args, PrintStream out) {
    String sub = args.isEmpty() ? "" : args.getFirst();
    Args a =
        Args.parse(args.isEmpty() ? args : args.subList(1, args.size()), Set.of("write-config"));
    int threads = a.integer("threads", Runtime.getRuntime().availableProcessors());
    if (threads < 1) {
      throw new Args.UsageException("--threads must be at least 1");
    }
    try {
      switch (sub) {
        case "names" -> names(a, threads, out);
        case "listings" -> listings(a, out);
        case "features" -> features(a, threads, out);
        case "scores" -> scores(a, threads, out);
        case "floor" -> floor(a, threads, out);
        case "listing-table" -> listingTable(a, out);
        case "domains" -> domains(a, threads, out);
        case "pieces" -> pieces(a, threads, out);
        case "stored-domains" -> storedDomains(a, threads, out);
        default ->
            throw new Args.UsageException(
                "dataset needs a subcommand: names | listings | features | scores | floor"
                    + " | listing-table | domains | pieces | stored-domains");
      }
    } catch (IOException e) {
      throw new UncheckedIOException("dataset " + sub + " failed", e);
    }
  }

  private static void names(Args a, int threads, PrintStream out) throws IOException {
    Path file = Path.of(a.required("out"));
    out.println(
        SliceNames.write(TuneCommand.slices(Path.of(a.required("slice"))), threads, NAMES, file));
  }

  private static void listings(Args a, PrintStream out) throws IOException {
    Path json = Path.of(a.get("watchlist", WatchlistCommand.DEFAULT_WATCHLIST));
    Path dir = Path.of(a.required("out"));
    Files.createDirectories(dir);
    out.println(
        Listings.write(
            Path.of(a.required("feeds-public")),
            Path.of(a.required("feeds-private")),
            TrancoList.read(Watchlist.load(json).trancoFile(json)),
            dir));
  }

  private static void listingTable(Args a, PrintStream out) throws IOException {
    Path json = Path.of(a.get("watchlist", WatchlistCommand.DEFAULT_WATCHLIST));
    out.println(
        "hosts\t"
            + ListingTable.write(
                Path.of(a.required("feeds-public")),
                Path.of(a.required("feeds-private")),
                Path.of(a.required("openphish")),
                TrancoList.read(Watchlist.load(json).trancoFile(json)),
                Path.of(a.required("out"))));
  }

  private static void domains(Args a, int threads, PrintStream out) throws IOException {
    int domains =
        SliceDomains.write(
            TuneCommand.slices(Path.of(a.required("slice"))), threads, Path.of(a.required("out")));
    out.println("domains\t" + domains);
  }

  private static void storedDomains(Args a, int threads, PrintStream out) throws IOException {
    BrandIndex index = MatchCommand.index(a);
    int domains =
        StoredDomains.write(
            index,
            JobSupport.scorer(a, index.watchlist()),
            TuneCommand.slices(Path.of(a.required("slice"))),
            threads,
            Path.of(a.required("out")));
    out.println("domains\t" + domains);
  }

  private static void pieces(Args a, int threads, PrintStream out) throws IOException {
    BrandIndex index = MatchCommand.index(a);
    WeightConfig lists = WeightConfig.load(Path.of(a.get("lists", "config/scorer-v2.json")));
    long names =
        PieceFile.write(
            index,
            PieceFeatures.forTraining(lists, index.watchlist()),
            Path.of(a.required("names")),
            threads,
            Path.of(a.required("out")));
    out.println("names\t" + names);
  }

  private static void features(Args a, int threads, PrintStream out) throws IOException {
    BrandIndex index = MatchCommand.index(a);
    FeatureExtractor extractor =
        FeatureExtractor.forTraining(
            ScorerConfig.load(Path.of(a.get("lists", "config/scorer-v1.json"))),
            Path.of(a.get("service-labels", "config/service-labels.txt")),
            index.watchlist());
    long records =
        FeatureFile.write(
            index,
            extractor,
            Path.of(a.required("names")),
            Path.of(a.required("listed")),
            Path.of(a.required("positives")),
            threads,
            Path.of(a.required("out")));
    out.println("records\t" + records);
  }

  private static void scores(Args a, int threads, PrintStream out) throws IOException {
    BrandIndex index = MatchCommand.index(a);
    int domains =
        DomainScores.write(
            index,
            JobSupport.scorer(a, index.watchlist()),
            Path.of(a.required("names")),
            threads,
            Path.of(a.required("out")));
    out.println("domains\t" + domains);
  }

  private static void floor(Args a, int threads, PrintStream out) throws IOException {
    BrandIndex index = MatchCommand.index(a);
    List<FloorRule.Step> steps =
        FloorRule.apply(
            index,
            JobSupport.scorer(a, index.watchlist()),
            TuneCommand.slices(Path.of(a.required("slice"))),
            threads);
    for (FloorRule.Step s : steps) {
      out.printf(
          Locale.ROOT,
          "floor\t%.2f\trows/day\t%d\tdomains in the slice\t%d%n",
          s.floor(),
          s.rowsPerDay(),
          s.domainsInSlice());
    }
    if (a.flag("write-config")) {
      Path json = Path.of(a.required("scorer"));
      Files.writeString(
          json,
          Files.readString(json)
              .replaceFirst("(\"scoreFloor\":\\s*)[0-9.]+", "$1" + steps.getLast().floor()));
    }
  }
}
