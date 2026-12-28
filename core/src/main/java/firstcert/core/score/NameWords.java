package firstcert.core.score;

import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.match.TokenBounds;
import firstcert.core.watchlist.Brand;
import java.util.List;
import java.util.Set;

/** The keywords of a name and the words around a match; the same rules for every scorer. */
record NameWords(Set<String> keywords) {

  /** A keyword that is a word of its own. */
  record Keyword(String word, int labelIndex, int start) {
    boolean countsFor(Match m, Brand brand) {
      boolean overlaps =
          labelIndex == m.labelIndex() && start < m.end() && m.start() < start + word.length();
      return !overlaps && !word.equals(brand.label());
    }
  }

  /** Adds the keywords that are words of their own in a label. */
  void addKeywords(String label, int labelIndex, List<Keyword> out) {
    int start = 0;
    for (int i = 0; i <= label.length(); i++) {
      if (i == label.length() || TokenBounds.isSeparator(label.charAt(i))) {
        String word = label.substring(start, i);
        if (keywords.contains(word)) {
          out.add(new Keyword(word, labelIndex, start));
        }
        start = i + 1;
      }
    }
  }

  /**
   * What is directly next to a match.
   *
   * @param keyword a keyword touches it
   * @param inside there is a letter next to it that does not belong to such a keyword
   */
  record Around(boolean keyword, boolean inside) {}

  Around around(Match m, String label, Brand brand) {
    boolean before = keywordEndsAt(label, m.start(), brand);
    boolean after = keywordStartsAt(label, m.end(), brand);
    boolean startsWord =
        m.start() == 0 || TokenBounds.isSeparator(label.charAt(m.start() - 1)) || before;
    boolean endsWord =
        m.end() == label.length() || TokenBounds.isSeparator(label.charAt(m.end())) || after;
    return new Around(before || after, !startsWord || !endsWord);
  }

  static MatchClass classOf(Match m, boolean inside) {
    return switch (m.type()) {
      case EXACT -> inside ? MatchClass.EXACT_INSIDE : MatchClass.EXACT_WORD;
      case TYPO -> MatchClass.TYPO;
      case APPROX -> MatchClass.APPROX;
    };
  }

  /** Whether a match is ignored whatever its class: an ordinary word, or a too short brand. */
  static boolean isIgnored(
      Match m, String label, Brand brand, Set<String> ordinaryWords, int approxMinBrandLength) {
    return (m.type() != MatchType.EXACT
            && ordinaryWords.contains(label.substring(m.start(), m.end())))
        || (m.type() == MatchType.APPROX && brand.label().length() < approxMinBrandLength);
  }

  private boolean keywordEndsAt(String label, int end, Brand brand) {
    return keywords.stream()
        .anyMatch(k -> !k.equals(brand.label()) && label.startsWith(k, end - k.length()));
  }

  private boolean keywordStartsAt(String label, int start, Brand brand) {
    return keywords.stream().anyMatch(k -> !k.equals(brand.label()) && label.startsWith(k, start));
  }
}
