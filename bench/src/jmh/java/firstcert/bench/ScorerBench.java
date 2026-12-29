package firstcert.bench;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.score.NameScorer;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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

/**
 * Time per certificate name on one thread with 200,000 brands, for the scores of matches that are
 * already found and for matching and scoring together. Names as in {@link ContainmentBench}.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(2)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class ScorerBench {
  // JMH runs in the bench module's directory.
  private static final Path ROOT = Path.of("..");

  @Param({"scorer-v1.json", "scorer-v2.json", "scorer-v3.json"})
  public String scorer = "";

  private record Found(NormalizedName name, List<Match> matches) {}

  private final List<Found> names = new ArrayList<>();
  private @Nullable BrandIndex index;
  private @Nullable NameScorer measured;

  @Setup
  public void setup() {
    Path json = ROOT.resolve("data/watchlist/watchlist-v1.json");
    Watchlist w = Watchlist.load(json);
    BrandIndex built = BrandIndex.build(w, TrancoList.read(w.trancoFile(json)));
    measured = NameScorer.load(ROOT.resolve("config").resolve(scorer), w);
    names.clear();
    FixtureNames.sample().forEach(n -> names.add(new Found(n, built.match(n))));
    index = built;
  }

  @Benchmark
  @OperationsPerInvocation(FixtureNames.COUNT)
  public double score() {
    NameScorer measured = Objects.requireNonNull(this.measured);
    double sum = 0;
    for (Found f : names) {
      sum += measured.score(f.name(), f.matches());
    }
    return sum;
  }

  @Benchmark
  @OperationsPerInvocation(FixtureNames.COUNT)
  public double matchAndScore() {
    BrandIndex index = Objects.requireNonNull(this.index);
    NameScorer measured = Objects.requireNonNull(this.measured);
    double sum = 0;
    for (Found f : names) {
      sum += measured.score(f.name(), index.match(f.name()));
    }
    return sum;
  }
}
