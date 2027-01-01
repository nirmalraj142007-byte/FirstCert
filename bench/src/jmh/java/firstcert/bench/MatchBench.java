package firstcert.bench;

import firstcert.core.baseline.AhoCorasickMatcher;
import firstcert.core.baseline.NaiveMatcher;
import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.score.NameScorer;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.BenchmarkParams;

/**
 * Time to match one certificate name, or one whole log entry, by path, engine and number of brands,
 * on one thread.
 *
 * <p>Each path contains the one before it: {@code exact}; {@code typo} is exact and typo matches;
 * {@code approx} is everything {@link BrandIndex#match} finds; {@code full} is the whole work of
 * the pipeline on a log entry with scorer v3 ({@link EntryMatcher}). Every engine gets the same
 * normalized names, asks the same Tranco filter first and returns a {@code List<Match>}. Building
 * is not measured. A trial of a baseline only starts if it finds the same matches as the index.
 *
 * <p>Combinations that do not exist or do not fit into the heap end in {@link #setup} with a line
 * {@code # skipped}; the others print a line {@code # case}. {@code scripts/bench.py} reads both.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(3)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class MatchBench {
  // JMH runs in the bench module's directory.
  private static final Path ROOT = Path.of("..");

  /** Names in one call; a call takes the next ones of the sample. */
  private static final int BATCH = 100;

  /** Naive search gets only one batch from this number of brands on. */
  private static final int MANY_BRANDS = 100_000;

  private static final int ENTRIES = SliceTiles.COUNT * 256;

  @Param({"1000", "10000", "100000", "200000", "1000000"})
  public int brands;

  @Param({"exact", "typo", "approx", "full"})
  public String path = "";

  @Param({"custom", "ahocorasick", "naive"})
  public String engine = "";

  /** One way to find the brands in a name. */
  interface Engine {
    List<Match> match(NormalizedName name);
  }

  private Engine measured = n -> List.of();
  private NormalizedName[] names = {};
  private int next;
  private @Nullable EntryMatcher entries;
  private List<byte[]> tiles = List.of();

  @Setup
  public void setup(BenchmarkParams params) {
    boolean perEntry = params.getBenchmark().endsWith(".perEntry");
    if (perEntry != path.equals("full")) {
      throw skip("path full is measured per entry, all others per name");
    }
    if (engine.equals("ahocorasick") && !path.equals("exact")) {
      throw skip("Aho-Corasick finds exact matches only");
    }
    if (engine.equals("naive") && !path.equals("exact") && !path.equals("typo")) {
      throw skip("naive search has exact and typo matches only");
    }
    try {
      build();
    } catch (OutOfMemoryError e) {
      entries = null;
      measured = n -> List.of();
      throw skip(
          "does not fit into a heap of " + (Runtime.getRuntime().maxMemory() >> 20) + " MiB");
    }
  }

  private void build() {
    TrancoList tranco = BenchWatchlists.tranco(ROOT);
    Watchlist watchlist = BenchWatchlists.build(ROOT, tranco, brands);
    BrandIndex index = BrandIndex.build(watchlist, tranco);
    if (path.equals("full")) {
      NameScorer v3 = NameScorer.load(ROOT.resolve("config/scorer-v3.json"), watchlist);
      entries = new EntryMatcher(index, v3);
      tiles = SliceTiles.sample(ROOT);
      EntryMatcher.Totals t = entries.match(tiles);
      if (t.entries() != ENTRIES) {
        throw new IllegalStateException("set ENTRIES to " + t.entries());
      }
      report(watchlist, "entries", ENTRIES, 0, t.alerts());
      return;
    }
    names = names(index, engine.equals("naive") && brands >= MANY_BRANDS);
    Engine custom =
        switch (path) {
          case "exact" -> index::matchExact;
          case "typo" -> index::matchExactAndTypo;
          case "approx" -> index::match;
          default -> throw new IllegalArgumentException("unknown path " + path);
        };
    measured =
        switch (engine) {
          case "custom" -> custom;
          case "ahocorasick" ->
              new AhoCorasickMatcher(watchlist, index::isTrancoDomain)::matchExact;
          case "naive" -> naive(new NaiveMatcher(watchlist, index::isTrancoDomain));
          default -> throw new IllegalArgumentException("unknown engine " + engine);
        };
    int listed = 0;
    int matches = 0;
    for (NormalizedName n : names) {
      List<Match> found = measured.match(n);
      listed += index.isTrancoDomain(n.registrable()) ? 1 : 0;
      matches += found.size();
      requireSame(n, found, custom.match(n));
    }
    if (matches == 0) {
      throw new IllegalStateException("no matches to compare");
    }
    report(watchlist, "names", names.length, listed, matches);
  }

  private Engine naive(NaiveMatcher m) {
    if (path.equals("exact")) {
      return m::matchExact;
    }
    return n -> {
      List<Match> all = new ArrayList<>(m.matchExact(n));
      all.addAll(m.matchTypo(n));
      return List.copyOf(all);
    };
  }

  /**
   * All names of the sample, or the first hundred with the same share of names that end at the
   * Tranco filter, which would otherwise decide the average.
   */
  private static NormalizedName[] names(BrandIndex index, boolean oneBatch) {
    List<NormalizedName> all = FixtureNames.sample();
    if (!oneBatch) {
      return all.toArray(NormalizedName[]::new);
    }
    List<NormalizedName> listed =
        all.stream().filter(n -> index.isTrancoDomain(n.registrable())).toList();
    int ofListed = Math.round((float) listed.size() * BATCH / all.size());
    List<NormalizedName> some = new ArrayList<>(listed.subList(0, ofListed));
    all.stream()
        .filter(n -> !index.isTrancoDomain(n.registrable()))
        .limit(BATCH - ofListed)
        .forEach(some::add);
    return some.toArray(NormalizedName[]::new);
  }

  /** The engines report in different orders; a name never has a match twice. */
  private void requireSame(NormalizedName n, List<Match> found, List<Match> expected) {
    Set<Match> distinct = new HashSet<>(found);
    if (distinct.size() != found.size() || !distinct.equals(new HashSet<>(expected))) {
      throw new IllegalStateException(
          engine + " differs on " + n.ascii() + ": " + found + ", the index " + expected);
    }
  }

  private String combination() {
    return String.format(
        Locale.ROOT, "\"path\": \"%s\", \"engine\": \"%s\", \"brands\": %d", path, engine, brands);
  }

  private void report(Watchlist w, String unit, int sample, int listed, int found) {
    System.out.printf(
        Locale.ROOT,
        "# case {%s, \"actual_brands\": %d, \"unit\": \"%s\", \"sample\": %d, \"listed\": %d,"
            + " \"found\": %d}%n",
        combination(),
        w.brands().size(),
        unit,
        sample,
        listed,
        found);
  }

  private IllegalStateException skip(String reason) {
    System.out.printf("# skipped {%s, \"reason\": \"%s\"}%n", combination(), reason);
    return new IllegalStateException("skipped: " + reason);
  }

  /** The average over the sample. The result depends on every match, but not on their order. */
  @Benchmark
  @OperationsPerInvocation(BATCH)
  public long perName() {
    long checksum = 0;
    int from = next;
    for (int i = from; i < from + BATCH; i++) {
      checksum += match(names[i]);
    }
    next = from + BATCH == names.length ? 0 : from + BATCH;
    return checksum;
  }

  /** The distribution over the names, for the median. */
  @Benchmark
  @BenchmarkMode(Mode.SampleTime)
  public long oneName() {
    NormalizedName n = names[next];
    next = next + 1 == names.length ? 0 : next + 1;
    return match(n);
  }

  private long match(NormalizedName n) {
    long checksum = 0;
    for (Match m : measured.match(n)) {
      checksum += 31L * (31L * m.brandId() + m.labelIndex()) + 7L * m.start() + m.end();
    }
    return checksum;
  }

  @Benchmark
  @OperationsPerInvocation(ENTRIES)
  public Object perEntry() {
    return Objects.requireNonNull(entries).match(tiles);
  }
}
