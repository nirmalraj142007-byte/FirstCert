package firstcert.bench;

import firstcert.core.match.BrandIndex;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.NameScorer;
import firstcert.core.score.ScoredMatch;
import firstcert.ct.CertNames;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LogEntry;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What the pipeline does with a tile once it is there: decode, extract the names, normalize, match
 * and score them. The same steps as {@code EntryProcessor} and {@code CertificateMatcher} of app,
 * which bench does not use; without the Merkle root of the tile and without storing anything.
 */
final class EntryMatcher {
  private final BrandIndex index;
  private final NameScorer scorer;
  private final Normalizer normalizer = new Normalizer();

  EntryMatcher(BrandIndex index, NameScorer scorer) {
    this.index = index;
    this.scorer = scorer;
  }

  /**
   * Totals of some tiles.
   *
   * @param names different names of each certificate
   * @param alerts names at or above the floor
   * @param scores sum of all scores
   */
  record Totals(int entries, int names, int alerts, double scores) {}

  Totals match(List<byte[]> tiles) {
    int entries = 0;
    int names = 0;
    int alerts = 0;
    double scores = 0;
    for (byte[] tile : tiles) {
      for (LogEntry e : LeafDecoder.decode(tile, 0).entries()) {
        entries++;
        CertNames cert = CertNames.extract(e);
        List<String> raw = new ArrayList<>(cert.dnsNames());
        cert.commonName().ifPresent(raw::add);
        Set<String> seen = new HashSet<>();
        for (String s : raw) {
          if (normalizer.normalize(s) instanceof Normalized(NormalizedName n)
              && seen.add(n.ascii())) {
            for (ScoredMatch m : scorer.rate(n, index.match(n))) {
              scores += m.score();
              alerts += m.score() >= scorer.scoreFloor() ? 1 : 0;
            }
          }
        }
        names += seen.size();
      }
    }
    return new Totals(entries, names, alerts, scores);
  }
}
