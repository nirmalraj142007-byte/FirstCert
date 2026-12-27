package firstcert.bench;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.WatchlistBuilder;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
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
 * Time of the brand index per certificate name on one thread, for exact matches alone and for exact
 * matches plus typos. The names are those of {@link ContainmentBench}. Building is not measured.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(3)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class TypoBench {
  private static final String TRANCO_ID = "382KL";
  // JMH runs in the bench module's directory.
  private static final Path TRANCO = Path.of("..", "data", "tranco", TRANCO_ID + ".csv.gz");

  @Param({"10000", "200000"})
  public int brands;

  @Param({"exact", "exact+typo"})
  public String paths = "";

  private Function<NormalizedName, List<Match>> measured = n -> List.of();
  private NormalizedName[] names = {};

  @Setup
  public void setup() {
    BrandIndex index =
        BrandIndex.build(
            WatchlistBuilder.build(TRANCO, TRANCO_ID, brands, WatchlistBuilder.defaultStopwords()),
            TrancoList.read(TRANCO));
    names = FixtureNames.sample().toArray(NormalizedName[]::new);
    measured =
        switch (paths) {
          case "exact" -> index::matchExact;
          case "exact+typo" -> index::match;
          default -> throw new IllegalArgumentException("unknown paths " + paths);
        };
    int matches = 0;
    for (NormalizedName n : names) {
      matches += measured.apply(n).size();
    }
    System.out.printf("# %d matches in %d names, %s%n", matches, names.length, index.stats());
  }

  /** All names once; the result depends on every match. */
  @Benchmark
  @OperationsPerInvocation(FixtureNames.COUNT)
  public long match() {
    long checksum = 0;
    for (NormalizedName n : names) {
      for (Match m : measured.apply(n)) {
        checksum += 31L * m.brandId() + 7L * m.start() + m.end() + m.distance();
      }
    }
    return checksum;
  }
}
