package firstcert.app.pipeline;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.NameScorer;
import firstcert.core.score.ScoredMatch;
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

  /** Added to the brand ids of the index; above 0 only alerts with a brand are wanted. */
  private final int firstBrandId;

  public CertificateMatcher(BrandIndex index, NameScorer scorer) {
    this(index, scorer, 0);
  }

  private CertificateMatcher(BrandIndex index, NameScorer scorer, int firstBrandId) {
    this.index = index;
    this.scorer = scorer;
    this.firstBrandId = firstBrandId;
  }

  /**
   * For an index of brands that were added to a watchlist later. It gives only alerts of these
   * brands, with their ids in the whole watchlist.
   *
   * @param index has the added brands alone, from id 0 on
   * @param scorer made for the watchlist of this index
   * @param firstBrandId the id of its first brand in the whole watchlist
   */
  public static CertificateMatcher ofAddedBrands(
      BrandIndex index, NameScorer scorer, int firstBrandId) {
    if (firstBrandId < 1) {
      throw new IllegalArgumentException("brands are added after others, not at " + firstBrandId);
    }
    return new CertificateMatcher(index, scorer, firstBrandId);
  }

  /** Alerts with a lower score are not worth storing. */
  public double scoreFloor() {
    return scorer.scoreFloor();
  }

  /**
   * Counts the names of a certificate.
   *
   * @param searched different names that were searched
   * @param rejected names that are not valid
   */
  public record Names(int searched, int rejected) {}

  /** A name and its matches, which can be none. */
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

  /** Adds what the scorer rates the names of a log entry with to {@code out}, also with 0. */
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
    Different different = different(normalizer, names);
    return new Search(different.names().size(), different.rejected(), matches(different.names()));
  }

  /**
   * The names of a certificate that can be matched, each once.
   *
   * @param rejected names that are not valid
   */
  public record Different(List<NormalizedName> names, int rejected) {}

  /** Normalizes the names of a certificate. */
  public static Different different(Normalizer normalizer, List<String> names) {
    int rejected = 0;
    List<NormalizedName> different = new ArrayList<>();
    // Most certificates list both x.com and *.x.com, which are the same name here.
    Set<String> seen = new HashSet<>();
    for (String s : names) {
      if (!(normalizer.normalize(s) instanceof Normalized(NormalizedName n))) {
        rejected++;
      } else if (seen.add(n.ascii())) {
        different.add(n);
      }
    }
    return new Different(different, rejected);
  }

  private List<Found> matches(List<NormalizedName> names) {
    return names.stream().map(n -> new Found(n, index.match(n))).toList();
  }

  /** What the scorer rates these names with, also with 0. */
  public List<AlertCandidate> rate(
      String log, long entryIndex, byte[] leafHash, long ctTimeMillis, List<NormalizedName> names) {
    List<AlertCandidate> out = new ArrayList<>();
    Search search = new Search(names.size(), 0, matches(names));
    score(log, entryIndex, leafHash, ctTimeMillis, search, out);
    return out;
  }

  /** Adds what the scorer rates the names of a search with to {@code out}, also with 0. */
  public void score(
      String log,
      long entryIndex,
      byte[] leafHash,
      long ctTimeMillis,
      Search search,
      List<AlertCandidate> out) {
    for (Found f : search.found) {
      NormalizedName n = f.name();
      for (ScoredMatch s : scorer.rate(n, f.matches())) {
        Match match = s.match();
        if (firstBrandId > 0) {
          if (match == null) {
            continue; // suspicious without a brand, which the first run has seen
          }
          match = withBrandId(match, firstBrandId + match.brandId());
        }
        out.add(
            new AlertCandidate(
                log,
                entryIndex,
                leafHash,
                ctTimeMillis,
                n.ascii(),
                n.skeleton(),
                n.registrable(),
                match,
                s.score()));
      }
    }
  }

  private static Match withBrandId(Match m, int id) {
    return new Match(id, m.labelIndex(), m.start(), m.end(), m.type(), m.distance());
  }
}
