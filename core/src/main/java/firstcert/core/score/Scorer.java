package firstcert.core.score;

import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.match.TokenBounds;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Tells how much a match looks like phishing:
 *
 * <pre>
 * score = type weight * rank weight [* inside-word factor] + keyword bonus + hyphen bonus
 * rank weight = see {@link RankWeight}
 * </pre>
 *
 * <p>The two bonuses are for the skeleton labels left of the public suffix. Words in them end at
 * hyphens, digits and the ends of the label. A keyword is a whole word, or it touches the match
 * without a gap, whatever is on its other side ("support" in "facebooksupportdesk"). A keyword that
 * overlaps the match, or is the matched brand, does not count for that match.
 *
 * <p>The inside-word factor applies when a letter is directly before or after the match, unless it
 * belongs to such a touching keyword.
 *
 * <p>Some matches are ignored, which is a score of 0: those of a {@link MatchClass} that is
 * suppressed for the brand, TYPO and APPROX matches of an ordinary word, and APPROX matches of a
 * brand that is too short. All numbers are in {@link ScorerConfig}. Thread-safe.
 */
public final class Scorer {
  /** Part of {@link ScorerConfig#sha256}: raise it when the same numbers give other scores. */
  static final int RULES_VERSION = 4;

  private final ScorerConfig config;
  private final Watchlist watchlist;

  /**
   * @param watchlist the one of the index that gives the matches
   */
  public Scorer(ScorerConfig config, Watchlist watchlist) {
    this.config = config;
    this.watchlist = watchlist;
  }

  public ScorerConfig config() {
    return config;
  }

  /** The score of a name: the highest one of its matches, or 0 without a match. */
  public double score(NormalizedName n, List<Match> matches) {
    return Arrays.stream(scores(n, matches)).max().orElse(0);
  }

  /** The score of each of a name's matches, in their order. */
  public double[] scores(NormalizedName n, List<Match> matches) {
    double[] scores = new double[matches.size()];
    if (scores.length == 0) {
      return scores;
    }
    int registrable = n.subdomainLabels().size();
    // The skeleton has the same labels as the ASCII form, so the suffix starts at the same label.
    String[] labels = Arrays.copyOf(n.skeleton().split("\\.", -1), registrable + 1);
    long hyphens = 0;
    List<Keyword> keywords = new ArrayList<>();
    for (int i = 0; i < labels.length; i++) {
      hyphens += labels[i].chars().filter(c -> c == '-').count();
      addKeywords(labels[i], i, keywords);
    }
    double hyphenBonus = config.hyphenBonus() * Math.min(config.maxHyphens(), hyphens);
    for (int i = 0; i < scores.length; i++) {
      Match m = matches.get(i);
      Brand brand = watchlist.brands().get(m.brandId());
      String label = labels[m.labelIndex()];
      if (isIgnored(m, label, brand)) {
        continue;
      }
      double score = typeWeight(m, label, m.labelIndex() == registrable) * rankWeight(brand);
      boolean before = keywordEndsAt(label, m.start(), brand);
      boolean after = keywordStartsAt(label, m.end(), brand);
      boolean inside = isInsideWord(m, label, before, after);
      if (isSuppressed(brand, classOf(m, inside))) {
        continue;
      }
      if (inside) {
        score *= config.insideWordFactor();
      }
      if (before || after || keywords.stream().anyMatch(k -> k.countsFor(m, brand))) {
        score += config.keywordBonus();
      }
      scores[i] = score + hyphenBonus;
    }
    return scores;
  }

  /** The class of one of a name's matches. */
  public MatchClass matchClass(NormalizedName n, Match m) {
    if (m.type() != MatchType.EXACT) {
      return classOf(m, false);
    }
    String label = n.skeleton().split("\\.", -1)[m.labelIndex()];
    Brand brand = watchlist.brands().get(m.brandId());
    boolean before = keywordEndsAt(label, m.start(), brand);
    boolean after = keywordStartsAt(label, m.end(), brand);
    return classOf(m, isInsideWord(m, label, before, after));
  }

  private static MatchClass classOf(Match m, boolean inside) {
    return switch (m.type()) {
      case EXACT -> inside ? MatchClass.EXACT_INSIDE : MatchClass.EXACT_WORD;
      case TYPO -> MatchClass.TYPO;
      case APPROX -> MatchClass.APPROX;
    };
  }

  /**
   * Whether there is a letter directly before or after the match.
   *
   * @param before whether a keyword ends where the match starts; its letters do not count
   * @param after whether a keyword starts where the match ends
   */
  private static boolean isInsideWord(Match m, String label, boolean before, boolean after) {
    boolean startsWord =
        m.start() == 0 || TokenBounds.isSeparator(label.charAt(m.start() - 1)) || before;
    boolean endsWord =
        m.end() == label.length() || TokenBounds.isSeparator(label.charAt(m.end())) || after;
    return !startsWord || !endsWord;
  }

  private boolean isSuppressed(Brand brand, MatchClass c) {
    Set<MatchClass> classes = config.suppressed().get(brand.label());
    return classes != null && classes.contains(c);
  }

  private boolean isIgnored(Match m, String label, Brand brand) {
    return (m.type() != MatchType.EXACT
            && config.ordinaryWords().contains(label.substring(m.start(), m.end())))
        || (m.type() == MatchType.APPROX && brand.label().length() < config.approxMinBrandLength());
  }

  private double typeWeight(Match m, String label, boolean inRegistrable) {
    return switch (m.type()) {
      case EXACT ->
          inRegistrable && m.end() - m.start() < label.length()
              ? config.exactInLongerRegistrableLabel()
              : config.exactInSubdomain();
      case TYPO -> m.distance() == 1 ? config.typoD1() : config.typoD2();
      case APPROX -> config.approx();
    };
  }

  private double rankWeight(Brand brand) {
    return config.rankWeight().of(brand, config.rankOffset());
  }

  private boolean keywordEndsAt(String label, int end, Brand brand) {
    return config.keywords().stream()
        .anyMatch(k -> !k.equals(brand.label()) && label.startsWith(k, end - k.length()));
  }

  private boolean keywordStartsAt(String label, int start, Brand brand) {
    return config.keywords().stream()
        .anyMatch(k -> !k.equals(brand.label()) && label.startsWith(k, start));
  }

  /** A keyword that is a word of its own. */
  private record Keyword(String word, int labelIndex, int start) {
    boolean countsFor(Match m, Brand brand) {
      boolean overlaps =
          labelIndex == m.labelIndex() && start < m.end() && m.start() < start + word.length();
      return !overlaps && !word.equals(brand.label());
    }
  }

  private void addKeywords(String label, int labelIndex, List<Keyword> out) {
    int start = 0;
    for (int i = 0; i <= label.length(); i++) {
      if (i == label.length() || TokenBounds.isSeparator(label.charAt(i))) {
        String word = label.substring(start, i);
        if (config.keywords().contains(word)) {
          out.add(new Keyword(word, labelIndex, start));
        }
        start = i + 1;
      }
    }
  }
}
