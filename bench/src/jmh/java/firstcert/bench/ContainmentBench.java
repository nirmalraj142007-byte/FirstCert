package firstcert.bench;

import firstcert.core.baseline.AhoCorasickMatcher;
import firstcert.core.baseline.NaiveMatcher;
import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import firstcert.core.watchlist.WatchlistBuilder;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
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

/**
 * Time to find the exactly contained brands of one certificate name, by engine and number of
 * brands.
 *
 * <p>Every engine gets the same normalized names, searches the same skeleton labels, asks the same
 * Tranco filter first and returns an unmodifiable {@code List<Match>}. Building an engine is not
 * measured. A trial only starts if all three engines find the same matches in every name.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(3)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class ContainmentBench {
  private static final String TRANCO_ID = "382KL";
  // JMH runs in the bench module's directory.
  private static final Path TRANCO = Path.of("..", "data", "tranco", TRANCO_ID + ".csv.gz");

  @Param({"1000", "10000", "200000"})
  public int brands;

  @Param({"custom", "ahocorasick", "naive"})
  public String engine = "";

  /** One way to find the brands in a name. */
  interface Engine {
    List<Match> match(NormalizedName name);
  }

  private Engine measured = n -> List.of();
  private NormalizedName[] names = {};

  @Setup
  public void setup() {
    Watchlist watchlist =
        WatchlistBuilder.build(TRANCO, TRANCO_ID, brands, WatchlistBuilder.defaultStopwords());
    if (watchlist.brands().size() != brands) {
      throw new IllegalStateException("only " + watchlist.brands().size() + " brands in the list");
    }
    BrandIndex index = BrandIndex.build(watchlist, TrancoList.read(TRANCO));
    Map<String, Engine> engines =
        Map.of(
            "custom", index::matchExact,
            "ahocorasick", new AhoCorasickMatcher(watchlist, index::isTrancoDomain)::matchExact,
            "naive", new NaiveMatcher(watchlist, index::isTrancoDomain)::matchExact);
    names = FixtureNames.sample().toArray(NormalizedName[]::new);
    requireSameMatches(engines, index);
    Engine chosen = engines.get(engine);
    if (chosen == null) {
      throw new IllegalArgumentException("unknown engine " + engine);
    }
    measured = chosen;
  }

  private void requireSameMatches(Map<String, Engine> engines, BrandIndex index) {
    int listed = 0;
    int matches = 0;
    for (NormalizedName n : names) {
      List<Match> expected = null;
      for (Map.Entry<String, Engine> e : engines.entrySet()) {
        List<Match> found = e.getValue().match(n);
        if (expected == null) {
          expected = found;
          matches += found.size();
        }
        // The engines report in different orders; a name never has a match twice.
        Set<Match> distinct = new HashSet<>(found);
        if (distinct.size() != found.size() || !distinct.equals(new HashSet<>(expected))) {
          throw new IllegalStateException(
              e.getKey() + " differs on " + n.ascii() + ": " + found + ", others " + expected);
        }
      }
      listed += index.isTrancoDomain(n.registrable()) ? 1 : 0;
    }
    if (matches == 0) {
      throw new IllegalStateException("no matches to compare");
    }
    System.out.printf(
        "# engines agree: %d names, %d on the Tranco list, %d matches%n",
        names.length, listed, matches);
  }

  /** All names once; the result depends on every match, but not on their order. */
  @Benchmark
  @OperationsPerInvocation(FixtureNames.COUNT)
  public long match() {
    long checksum = 0;
    for (NormalizedName n : names) {
      for (Match m : measured.match(n)) {
        checksum += 31L * (31L * m.brandId() + m.labelIndex()) + 7L * m.start() + m.end();
      }
    }
    return checksum;
  }
}
