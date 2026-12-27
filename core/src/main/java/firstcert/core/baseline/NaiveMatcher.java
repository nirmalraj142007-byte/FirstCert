package firstcert.core.baseline;

import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Baseline: what a competent developer would ship first. Every brand is searched in every label,
 * one after the other, so the time per name grows with the number of brands. Thread-safe.
 */
public final class NaiveMatcher {
  private static final int MIN_TOKEN = 5;
  private static final int MAX_TOKEN = 26;

  private final Watchlist watchlist;
  private final Predicate<String> trancoDomain;

  /**
   * @param trancoDomain whether a registrable domain is on the Tranco list, e.g. {@code
   *     BrandIndex::isTrancoDomain}; a watchlist holds no listed domains
   */
  public NaiveMatcher(Watchlist w, Predicate<String> trancoDomain) {
    this.watchlist = w;
    this.trancoDomain = trancoDomain;
  }

  /**
   * Every occurrence of every brand in the skeleton labels left of the public suffix; nothing if
   * the name belongs to a domain on the Tranco list.
   */
  public List<Match> matchExact(NormalizedName n) {
    if (trancoDomain.test(n.registrable())) {
      return List.of();
    }
    List<Match> matches = new ArrayList<>();
    String[] labels = SkeletonLabels.of(n);
    for (int i = 0; i < labels.length; i++) {
      for (Brand b : watchlist.brands()) {
        String brand = b.label();
        for (int at = labels[i].indexOf(brand); at >= 0; at = labels[i].indexOf(brand, at + 1)) {
          matches.add(new Match(b.id(), i, at, at + brand.length(), MatchType.EXACT, 0));
        }
      }
    }
    return List.copyOf(matches);
  }

  /**
   * Brands within k edits of a token of the registrable label that do not occur inside the token: k
   * is 1 for brands shorter than 10 characters and 2 for longer ones. The tokens are the whole
   * label and, if it has hyphens, the parts between them, each only with 5 to 26 characters.
   * Nothing for a domain on the Tranco list.
   */
  public List<Match> matchTypo(NormalizedName n) {
    if (trancoDomain.test(n.registrable())) {
      return List.of();
    }
    String[] labels = SkeletonLabels.of(n);
    int labelIndex = labels.length - 1;
    String label = labels[labelIndex];
    List<Match> matches = new ArrayList<>();
    if (label.indexOf('-') >= 0) {
      matchToken(label, labelIndex, 0, label.length(), matches);
    }
    int start = 0;
    for (int i = 0; i <= label.length(); i++) {
      if (i == label.length() || label.charAt(i) == '-') {
        if (i > start) {
          matchToken(label, labelIndex, start, i, matches);
        }
        start = i + 1;
      }
    }
    return List.copyOf(matches);
  }

  private void matchToken(String label, int labelIndex, int start, int end, List<Match> matches) {
    if (end - start < MIN_TOKEN || end - start > MAX_TOKEN) {
      return;
    }
    String token = label.substring(start, end);
    for (Brand b : watchlist.brands()) {
      int k = b.label().length() < 10 ? 1 : 2;
      int distance = distance(token, b.label(), k);
      if (distance <= k && !token.contains(b.label())) {
        matches.add(new Match(b.id(), labelIndex, start, end, MatchType.TYPO, distance));
      }
    }
  }

  /**
   * The optimal string alignment distance of two strings (a swap of two adjacent characters is one
   * edit) if it is at most {@code k}, otherwise {@code k + 1}. Stops at the first row of the table
   * whose smallest value is above {@code k}.
   */
  static int distance(String a, String b, int k) {
    if (Math.abs(a.length() - b.length()) > k) {
      return k + 1;
    }
    int[] beforePrevious = new int[b.length() + 1];
    int[] previous = new int[b.length() + 1];
    int[] current = new int[b.length() + 1];
    for (int j = 0; j <= b.length(); j++) {
      previous[j] = j;
    }
    for (int i = 1; i <= a.length(); i++) {
      current[0] = i;
      int smallest = i;
      for (int j = 1; j <= b.length(); j++) {
        int substitution = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
        current[j] = Math.min(substitution, Math.min(previous[j], current[j - 1]) + 1);
        if (i > 1
            && j > 1
            && a.charAt(i - 1) == b.charAt(j - 2)
            && a.charAt(i - 2) == b.charAt(j - 1)) {
          current[j] = Math.min(current[j], beforePrevious[j - 2] + 1);
        }
        smallest = Math.min(smallest, current[j]);
      }
      if (smallest > k) {
        return k + 1;
      }
      int[] oldest = beforePrevious;
      beforePrevious = previous;
      previous = current;
      current = oldest;
    }
    return Math.min(previous[b.length()], k + 1);
  }
}
