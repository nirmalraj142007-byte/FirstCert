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
 * label, and with every token of the registrable label. Slow on purpose, so that it is obviously
 * correct, and without a limit on the work per name. It shares no search code with the index, nor
 * the edit distance.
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
   * The matches of the given types; nothing if the name belongs to a domain on the Tranco list.
   *
   * <p>EXACT: every occurrence of every brand in the skeleton labels left of the public suffix,
   * ordered by label, brand and position.
   *
   * <p>TYPO, after all EXACT ones: every brand that is 1 to k edits from a token of the registrable
   * skeleton label and does not occur inside that token, ordered by token and brand. The tokens are
   * the whole label and, if it has hyphens, the parts between them, each only with 5 to 26
   * characters. k is 1 for brands shorter than 10 characters and 2 for the others.
   *
   * @throws UnsupportedOperationException for APPROX
   */
  public List<Match> match(NormalizedName n, Watchlist w, Set<MatchType> types) {
    if (types.contains(MatchType.APPROX)) {
      throw new UnsupportedOperationException("APPROX is not implemented yet");
    }
    if (trancoDomain.test(n.registrable())) {
      return List.of();
    }
    List<Match> found = new ArrayList<>();
    String[] labels = n.skeleton().split("\\.", -1);
    // The registrable domain is one label plus the public suffix.
    int suffixLabels = n.registrable().split("\\.", -1).length - 1;
    int registrable = labels.length - suffixLabels - 1;
    if (types.contains(MatchType.EXACT)) {
      for (int i = 0; i <= registrable; i++) {
        addExact(labels[i], i, w, found);
      }
    }
    if (types.contains(MatchType.TYPO)) {
      String label = labels[registrable];
      addTypos(label, registrable, 0, w, found);
      if (label.contains("-")) {
        int start = 0;
        for (String part : label.split("-", -1)) {
          addTypos(part, registrable, start, w, found);
          start += part.length() + 1;
        }
      }
    }
    return List.copyOf(found);
  }

  private static void addExact(String label, int labelIndex, Watchlist w, List<Match> found) {
    for (Brand b : w.brands()) {
      int at = label.indexOf(b.label());
      while (at >= 0) {
        found.add(new Match(b.id(), labelIndex, at, at + b.label().length(), MatchType.EXACT, 0));
        at = label.indexOf(b.label(), at + 1);
      }
    }
  }

  private static void addTypos(
      String token, int labelIndex, int start, Watchlist w, List<Match> found) {
    if (token.length() < 5 || token.length() > 26) {
      return;
    }
    for (Brand b : w.brands()) {
      int distance = distance(token, b.label());
      int allowed = b.label().length() < 10 ? 1 : 2;
      if (distance <= allowed && !token.contains(b.label())) {
        int end = start + token.length();
        found.add(new Match(b.id(), labelIndex, start, end, MatchType.TYPO, distance));
      }
    }
  }

  /**
   * The optimal string alignment distance, from the full table: the fewest insertions, deletions,
   * substitutions and swaps of two adjacent characters, where no part is edited twice.
   */
  public static int distance(String a, String b) {
    int[][] d = new int[a.length() + 1][b.length() + 1];
    for (int i = 0; i <= a.length(); i++) {
      for (int j = 0; j <= b.length(); j++) {
        if (i == 0 || j == 0) {
          d[i][j] = i + j;
          continue;
        }
        int same = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
        d[i][j] = Math.min(d[i - 1][j - 1] + same, Math.min(d[i - 1][j], d[i][j - 1]) + 1);
        if (i > 1
            && j > 1
            && a.charAt(i - 1) == b.charAt(j - 2)
            && a.charAt(i - 2) == b.charAt(j - 1)) {
          d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
        }
      }
    }
    return d[a.length()][b.length()];
  }
}
