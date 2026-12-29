package firstcert.app.eval;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.NameScorer;
import firstcert.core.score.ScoredMatch;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The best score of every domain of a names file, to compare detectors. */
public final class DomainScores {

  /** The best name of a domain; its brand is empty if it has none. */
  private record Best(float score, String name, String brand) {
    static final Comparator<Best> ORDER =
        Comparator.comparingDouble(Best::score)
            .thenComparing(Best::name, Comparator.reverseOrder())
            .thenComparing(Best::brand, Comparator.reverseOrder());
  }

  private DomainScores() {}

  /**
   * Writes registrable domain, score, name and brand of every domain with a score above 0; the
   * brand is empty for a name without one.
   *
   * @param names registrable domain, tab, name on every line
   * @return the number of domains written
   */
  public static int write(BrandIndex index, NameScorer scorer, Path names, int threads, Path out)
      throws IOException {
    Map<String, Best> best = new ConcurrentHashMap<>();
    Normalizer normalizer = new Normalizer();
    Parallel.lines(
        names,
        threads,
        lines -> {
          for (String line : lines) {
            if (!(normalizer.normalize(line.substring(line.indexOf('\t') + 1))
                instanceof Normalized(NormalizedName n))) {
              continue;
            }
            for (ScoredMatch s : scorer.rate(n, index.match(n))) {
              if (s.score() > 0) {
                Match m = s.match();
                String brand = m == null ? "" : index.watchlist().brands().get(m.brandId()).label();
                best.merge(
                    n.registrable(),
                    new Best((float) s.score(), n.ascii(), brand),
                    (a, b) -> Best.ORDER.compare(a, b) >= 0 ? a : b);
              }
            }
          }
        });
    List<String> lines = new ArrayList<>(best.size());
    best.forEach(
        (domain, b) -> lines.add(domain + "\t" + b.score() + "\t" + b.name() + "\t" + b.brand()));
    lines.sort(null);
    Files.write(out, lines);
    return lines.size();
  }
}
