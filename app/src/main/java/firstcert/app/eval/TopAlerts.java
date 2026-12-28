package firstcert.app.eval;

import firstcert.app.pipeline.AlertCandidate;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/** Keeps the alerts with the highest scores. Thread-safe. */
final class TopAlerts {
  private static final Comparator<AlertCandidate> BEST_FIRST =
      Comparator.comparingDouble(AlertCandidate::score)
          .reversed()
          .thenComparing(AlertCandidate.ORDER);

  private final int size;
  private final PriorityQueue<AlertCandidate> worstFirst =
      new PriorityQueue<>(BEST_FIRST.reversed());

  /** Alerts below this score cannot enter any more; saves most of the locking. */
  private volatile double entryScore;

  TopAlerts(int size) {
    this.size = size;
  }

  void add(AlertCandidate a) {
    if (a.score() < entryScore) {
      return;
    }
    synchronized (this) {
      worstFirst.add(a);
      if (worstFirst.size() > size) {
        worstFirst.remove();
        entryScore = worstFirst.element().score();
      }
    }
  }

  synchronized List<AlertCandidate> sorted() {
    return worstFirst.stream().sorted(BEST_FIRST).toList();
  }
}
