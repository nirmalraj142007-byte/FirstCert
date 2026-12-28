package firstcert.app.pipeline;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.NameScorer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

/** Matches and scores the names of one certificate after the other. Thread-safe. */
public final class CertificateMatcher {
  private final BrandIndex index;
  private final NameScorer scorer;
  private final Normalizer normalizer = new Normalizer();

  public CertificateMatcher(BrandIndex index, NameScorer scorer) {
    this.index = index;
    this.scorer = scorer;
  }

  /**
   * Counts the names of a certificate.
   *
   * @param searched different names that were searched
   * @param rejected names that are not valid
   */
  public record Names(int searched, int rejected) {}

  /** A name and its matches. */
  private record Found(NormalizedName name, List<Match> matches) {}

  /** The matches in the names of one certificate. They do not depend on the scorer. */
  public static final class Search {
    private final List<Found> found;
    private final Names names;

    private Search(int searched, int rejected, List<Found> found) {
      this.names = new Names(searched, rejected);
      this.found = found;
    }

    public Names names() {
      return names;
    }

    /** Calls {@code each} for every match, with its name. */
    public void forEach(BiConsumer<NormalizedName, Match> each) {
      found.forEach(f -> f.matches().forEach(m -> each.accept(f.name(), m)));
    }
  }

  /** Adds every match in the names of a log entry to {@code out}, also those that score 0. */
  public Names match(
      String log,
      long entryIndex,
      byte[] leafHash,
      long ctTimeMillis,
      List<String> names,
      List<AlertCandidate> out) {
    Search search = search(names);
    score(log, entryIndex, leafHash, ctTimeMillis, search, out);
    return search.names();
  }

  /** Finds the matches in the names of a certificate, without scores. */
  public Search search(List<String> names) {
    int rejected = 0;
    List<Found> found = new ArrayList<>();
    // Most certificates list both x.com and *.x.com, which are the same name here.
    Set<String> seen = new HashSet<>();
    for (String s : names) {
      if (!(normalizer.normalize(s) instanceof Normalized(NormalizedName n))) {
        rejected++;
      } else if (seen.add(n.ascii())) {
        List<Match> matches = index.match(n);
        if (!matches.isEmpty()) {
          found.add(new Found(n, matches));
        }
      }
    }
    return new Search(seen.size(), rejected, found);
  }

  /** Adds the matches of a search with their scores to {@code out}, also those that score 0. */
  public void score(
      String log,
      long entryIndex,
      byte[] leafHash,
      long ctTimeMillis,
      Search search,
      List<AlertCandidate> out) {
    for (Found f : search.found) {
      NormalizedName n = f.name();
      double[] scores = scorer.scores(n, f.matches());
      for (int i = 0; i < scores.length; i++) {
        out.add(
            new AlertCandidate(
                log,
                entryIndex,
                leafHash,
                ctTimeMillis,
                n.ascii(),
                n.skeleton(),
                n.registrable(),
                f.matches().get(i),
                scores[i]));
      }
    }
  }
}
