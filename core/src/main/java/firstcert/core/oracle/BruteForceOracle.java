package firstcert.core.oracle;

import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The reference answer for the brand index: compares every brand with every position of every
 * label. Slow on purpose, so that it is obviously correct, and without a limit on the work per
 * name. It shares no search code with the index.
 */
public final class BruteForceOracle {
  private final Predicate<String> trancoDomain;

  /**
   * @param trancoDomain whether a registrable domain is on the Tranco list, e.g. {@code
   *     BrandIndex::isTrancoDomain}
   */
  public BruteForceOracle(Predicate<String> trancoDomain) {
    this.trancoDomain = trancoDomain;
  }

  /**
   * Every occurrence of every brand in the skeleton labels left of the public suffix, ordered by
   * label, brand and position; nothing if the name belongs to a domain on the Tranco list.
   *
   * @throws UnsupportedOperationException for match types other than EXACT
   */
  public List<Match> match(NormalizedName n, Watchlist w, Set<MatchType> types) {
    for (MatchType type : types) {
      if (type != MatchType.EXACT) {
        throw new UnsupportedOperationException(type + " is not implemented yet");
      }
    }
    if (types.isEmpty() || trancoDomain.test(n.registrable())) {
      return List.of();
    }
    List<Match> found = new ArrayList<>();
    String[] labels = n.skeleton().split("\\.", -1);
    // The registrable domain is one label plus the public suffix.
    int suffixLabels = n.registrable().split("\\.", -1).length - 1;
    for (int i = 0; i < labels.length - suffixLabels; i++) {
      for (Brand b : w.brands()) {
        int at = labels[i].indexOf(b.label());
        while (at >= 0) {
          found.add(new Match(b.id(), i, at, at + b.label().length(), MatchType.EXACT, 0));
          at = labels[i].indexOf(b.label(), at + 1);
        }
      }
    }
    return List.copyOf(found);
  }
}
