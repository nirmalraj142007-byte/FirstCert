package firstcert.app.eval;

import firstcert.app.eval.Tuner.Slice;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.app.pipeline.JdbcAlertSink;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Rule 4 of tuning for any scorer: the floor goes up from 0.10 in steps of 0.05 until at most
 * 50,000 rows a day are left. A row is the best match of one brand and registrable domain in one
 * log entry.
 */
public final class FloorRule {
  /** Far above every sum of weights. */
  private static final int STEPS = 1_000;

  /**
   * What a floor leaves.
   *
   * @param domainsInSlice different registrable domains in the slice, over both logs
   */
  public record Step(double floor, long rowsPerDay, long domainsInSlice) {}

  private FloorRule() {}

  /** Every step up to the chosen floor, which is the last one. */
  public static List<Step> apply(
      BrandIndex index, NameScorer scorer, List<Slice> slices, int threads) throws IOException {
    AtomicLongArray rows = new AtomicLongArray(STEPS);
    Map<String, Integer> best = new ConcurrentHashMap<>();
    CertificateMatcher matcher = new CertificateMatcher(index, scorer);
    List<Callable<Void>> tasks = new ArrayList<>();
    for (Slice slice : slices) {
      for (Path file : slice.files()) {
        tasks.add(() -> {
          SliceFile.read(
              file,
              slice.log(),
              e -> {
                if (e.timeMillis() < slice.fromMillis() || e.timeMillis() >= slice.toMillis()) {
                  return;
                }
                List<AlertCandidate> matches = new ArrayList<>();
                matcher.match(
                    slice.log(), e.index(), e.leafHash(), e.timeMillis(), e.names(), matches);
                matches.removeIf(a -> a.score() < floor(0));
                for (AlertCandidate a : JdbcAlertSink.onePerDomain(matches)) {
                  int step = highestStep(a.score());
                  rows.incrementAndGet(step);
                  best.merge(a.registrable(), step, Math::max);
                }
              });
          return null;
        });
      }
    }
    Parallel.run(tasks, threads);

    long[] domains = new long[STEPS];
    best.values().forEach(step -> domains[step]++);
    double days = (slices.getFirst().toMillis() - slices.getFirst().fromMillis()) / 86_400_000.0;
    long rowsLeft = 0;
    long domainsLeft = 0;
    for (int i = 0; i < STEPS; i++) {
      rowsLeft += rows.get(i);
      domainsLeft += domains[i];
    }
    List<Step> steps = new ArrayList<>();
    for (int i = 0; i < STEPS; i++) {
      steps.add(new Step(floor(i), Math.round(rowsLeft / days), domainsLeft));
      if (steps.getLast().rowsPerDay() <= Tuner.MAX_ALERTS_PER_DAY) {
        return steps;
      }
      rowsLeft -= rows.get(i);
      domainsLeft -= domains[i];
    }
    throw new IllegalStateException("no floor is high enough");
  }

  /** The highest step whose floor the score reaches. */
  static int highestStep(double score) {
    int step = Math.clamp((long) ((score - floor(0)) * 20), 0, STEPS - 1);
    while (step + 1 < STEPS && score >= floor(step + 1)) {
      step++;
    }
    while (step > 0 && score < floor(step)) {
      step--;
    }
    return step;
  }

  /** As the decimal number in the configuration file. */
  static double floor(int step) {
    return (Tuner.FIRST_FLOOR_PERCENT + step * Tuner.FLOOR_STEP_PERCENT) / 100.0;
  }
}
