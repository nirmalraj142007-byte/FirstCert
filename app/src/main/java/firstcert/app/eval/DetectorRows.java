package firstcert.app.eval;

import firstcert.app.eval.DomainRanking.Place;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.AlertSink;
import firstcert.app.pipeline.JdbcAlertSink;
import firstcert.app.pipeline.TileResult;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Counts the rows that each detector would store, without a database, and keeps the best name of
 * every registrable domain.
 */
public final class DetectorRows implements AlertSink {
  /** The best name of a domain. */
  public record Best(String domain, String name, float score) {
    private static final Comparator<Best> ORDER =
        Comparator.comparing((Best b) -> Place.of(b.domain(), b.score())).thenComparing(Best::name);
  }

  private static final class Found {
    /** Rows by score, rounded down. */
    final Map<Integer, Long> rows = new ConcurrentHashMap<>();

    final Map<String, Best> domains = new ConcurrentHashMap<>();
  }

  private final Predicate<AlertCandidate> stored;
  private final Map<Short, Found> detectors = new ConcurrentHashMap<>();

  /**
   * @param stored whether an alert reaches the floor of its detector
   */
  public DetectorRows(Predicate<AlertCandidate> stored) {
    this.stored = stored;
  }

  @Override
  public void accept(TileResult tile) {
    List<AlertCandidate> reached = tile.alerts().stream().filter(stored).toList();
    for (AlertCandidate a : JdbcAlertSink.onePerDomain(reached)) {
      Found f = detectors.computeIfAbsent(a.detector(), id -> new Found());
      f.rows.merge((int) Math.floor(a.score()), 1L, Long::sum);
      f.domains.merge(
          a.registrable(),
          new Best(a.registrable(), a.name(), (float) a.score()),
          (x, y) -> Best.ORDER.compare(x, y) <= 0 ? x : y);
    }
  }

  /**
   * What is left of a detector from a score on.
   *
   * @param rows alerts as the table would hold them
   * @param domains different registrable domains
   */
  public record Step(int score, long rows, long domains) {}

  /** For every whole score of a detector, the lowest first. */
  public List<Step> steps(short detector) {
    Found f = detectors.getOrDefault(detector, new Found());
    TreeMap<Integer, Long> domains = new TreeMap<>();
    f.domains.values().forEach(b -> domains.merge((int) Math.floor(b.score()), 1L, Long::sum));
    List<Step> steps = new ArrayList<>();
    long rows = 0;
    long left = 0;
    for (int score : new TreeMap<>(f.rows).descendingKeySet()) {
      rows += f.rows.getOrDefault(score, 0L);
      left += domains.getOrDefault(score, 0L);
      steps.addFirst(new Step(score, rows, left));
    }
    return steps;
  }

  /** The first domains of a detector in the order of the evaluation. */
  public List<Best> first(short detector, int count) {
    return detectors.getOrDefault(detector, new Found()).domains.values().stream()
        .sorted(Best.ORDER)
        .limit(count)
        .toList();
  }
}
