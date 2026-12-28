package firstcert.app.pipeline;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.Scorer;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Matches and scores the names of one certificate after the other. Thread-safe. */
public final class CertificateMatcher {
  private final BrandIndex index;
  private final Scorer scorer;
  private final Normalizer normalizer = new Normalizer();

  public CertificateMatcher(BrandIndex index, Scorer scorer) {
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

  /** Adds every match in the names of a log entry to {@code out}, also those that score 0. */
  public Names match(
      String log,
      long entryIndex,
      byte[] leafHash,
      long ctTimeMillis,
      List<String> names,
      List<AlertCandidate> out) {
    int rejected = 0;
    // Most certificates list both x.com and *.x.com, which are the same name here.
    Set<String> seen = new HashSet<>();
    for (String s : names) {
      if (!(normalizer.normalize(s) instanceof Normalized(NormalizedName n))) {
        rejected++;
      } else if (seen.add(n.ascii())) {
        List<Match> matches = index.match(n);
        double[] scores = scorer.scores(n, matches);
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
                  matches.get(i),
                  scores[i]));
        }
      }
    }
    return new Names(seen.size(), rejected);
  }
}
