package firstcert.app.eval;

import firstcert.app.eval.Tuner.Slice;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.app.pipeline.JdbcAlertSink;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which domains of a slice reach the floor, and which of them the database would show. Since it
 * keeps one alert per certificate, brand and registrable domain, that must be all of them; with one
 * per certificate and brand some were missing.
 */
public final class StoredDomains {
  private StoredDomains() {}

  /**
   * Writes domain, best score, and best score of its stored alerts (empty if none is stored) for
   * every domain with a score at or above the floor of the scorer; sorted.
   *
   * @return the number of domains
   */
  public static int write(
      BrandIndex index, NameScorer scorer, List<Slice> slices, int threads, Path out)
      throws IOException {
    CertificateMatcher matcher = new CertificateMatcher(index, scorer);
    Map<String, Double> best = new ConcurrentHashMap<>();
    Map<String, Double> stored = new ConcurrentHashMap<>();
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
                List<AlertCandidate> alerts = new ArrayList<>();
                matcher.match(
                    slice.log(), e.index(), e.leafHash(), e.timeMillis(), e.names(), alerts);
                alerts.removeIf(a -> a.score() < scorer.scoreFloor());
                alerts.forEach(a -> best.merge(a.registrable(), a.score(), Math::max));
                JdbcAlertSink.onePerDomain(alerts)
                    .forEach(a -> stored.merge(a.registrable(), a.score(), Math::max));
              });
          return null;
        });
      }
    }
    Parallel.run(tasks, threads);
    List<String> lines = new ArrayList<>(best.size());
    best.forEach((domain, score) -> {
      Double kept = stored.get(domain);
      lines.add(domain + "\t" + score + "\t" + (kept == null ? "" : kept));
    });
    lines.sort(null);
    Files.write(out, lines);
    return lines.size();
  }
}
