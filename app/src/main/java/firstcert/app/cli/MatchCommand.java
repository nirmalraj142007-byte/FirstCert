package firstcert.app.cli;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.IndexFile;
import firstcert.core.match.Match;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.normalize.Rejected;
import firstcert.core.score.ScoredMatch;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@code match <name>}: prints the brands found in a name, one per line: type, brand, label, span,
 * edit distance (d=0 for EXACT), score, microseconds. Scorer v3 rates only the best match. The time
 * is that of the whole lookup, not of the one match.
 */
final class MatchCommand {
  private static final int WARMUP = 5_000;
  private static final int TIMED = 1_001;

  private MatchCommand() {}

  static void run(List<String> args, PrintStream out) {
    if (args.isEmpty() || args.getFirst().startsWith("--")) {
      throw new Args.UsageException("expected 'match <name>'");
    }
    Args a = Args.parse(args.subList(1, args.size()), Set.of());
    NormalizedName name;
    switch (new Normalizer().normalize(args.getFirst())) {
      case Normalized n -> name = n.name();
      case Rejected r -> {
        out.println("REJECTED\t" + r.reason());
        return;
      }
    }
    BrandIndex index = index(a);

    List<Match> matches = index.match(name);
    List<ScoredMatch> ratings = JobSupport.scorer(a, index.watchlist()).rate(name, matches);
    if (matches.isEmpty()) {
      boolean listed = index.isTrancoDomain(name.registrable());
      String score = ratings.isEmpty() ? "" : "\t" + score(ratings.getFirst());
      out.println(
          "NO_MATCH\t" + name.registrable() + (listed ? "\tis on the Tranco list" : "") + score);
      return;
    }
    String micros = String.format(Locale.ROOT, "%.2f", medianNanos(index, name) / 1e3);
    String[] labels = name.skeleton().split("\\.", -1);
    for (ScoredMatch s : ratings) {
      Match m = s.match();
      if (m == null) {
        out.println("NO_BRAND\t" + name.registrable() + "\t" + score(s));
        continue;
      }
      out.println(
          String.join(
              "\t",
              m.type().name(),
              index.watchlist().brands().get(m.brandId()).label(),
              labels[m.labelIndex()],
              m.start() + "-" + m.end(),
              "d=" + m.distance(),
              score(s),
              micros + " us"));
    }
  }

  private static String score(ScoredMatch s) {
    return String.format(Locale.ROOT, "score=%.3f", s.score());
  }

  /** The index file given with --index, or else an index built from --watchlist. */
  static BrandIndex index(Args a) {
    String file = a.get("index");
    if (file != null) {
      return IndexFile.read(Path.of(file));
    }
    Path json = Path.of(a.get("watchlist", WatchlistCommand.DEFAULT_WATCHLIST));
    Watchlist w = Watchlist.load(json);
    return BrandIndex.build(w, TrancoList.read(w.trancoFile(json)));
  }

  /** Median lookup time after warm-up; the first calls of a JVM are interpreted and far slower. */
  private static long medianNanos(BrandIndex index, NormalizedName name) {
    for (int i = 0; i < WARMUP; i++) {
      index.match(name);
    }
    long[] nanos = new long[TIMED];
    for (int i = 0; i < TIMED; i++) {
      long t = System.nanoTime();
      index.match(name);
      nanos[i] = System.nanoTime() - t;
    }
    Arrays.sort(nanos);
    return nanos[TIMED / 2];
  }
}
