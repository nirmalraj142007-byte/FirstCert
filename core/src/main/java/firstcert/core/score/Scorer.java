package firstcert.core.score;

import firstcert.core.match.Match;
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
public final class Scorer implements NameScorer {
  /** Part of {@link ScorerConfig#sha256}: raise it when the same numbers give other scores. */
  static final int RULES_VERSION = 4;

  private final ScorerConfig config;
  private final Watchlist watchlist;
  private final NameWords words;

  /**
   * @param watchlist the one of the index that gives the matches
   */
  public Scorer(ScorerConfig config, Watchlist watchlist) {
    this.config = config;
    this.watchlist = watchlist;
    this.words = new NameWords(config.keywords());
  }

  public ScorerConfig config() {
    return config;
  }

  @Override
  public double scoreFloor() {
    return config.scoreFloor();
  }

  @Override
  public String sha256() {
    return config.sha256();
  }

  @Override
  public List<ScoredMatch> rate(NormalizedName n, List<Match> matches) {
    return ScoredMatch.each(matches, scores(n, matches));
  }

  /** The score of each of a name's matches, in their order; 0 for a match that is ignored. */
  public double[] scores(NormalizedName n, List<Match> matches) {
    double[] scores = new double[matches.size()];
    if (scores.length == 0) {
      return scores;
    }
    int registrable = n.subdomainLabels().size();
    // The skeleton has the same labels as the ASCII form, so the suffix starts at the same label.
    String[] labels = Arrays.copyOf(n.skeleton().split("\\.", -1), registrable + 1);
    long hyphens = 0;
    List<NameWords.Keyword> keywords = new ArrayList<>();
    for (int i = 0; i < labels.length; i++) {
      hyphens += labels[i].chars().filter(c -> c == '-').count();
      words.addKeywords(labels[i], i, keywords);
    }
    double hyphenBonus = config.hyphenBonus() * Math.min(config.maxHyphens(), hyphens);
    for (int i = 0; i < scores.length; i++) {
      Match m = matches.get(i);
      Brand brand = watchlist.brands().get(m.brandId());
      String label = labels[m.labelIndex()];
      if (NameWords.isIgnored(
          m, label, brand, config.ordinaryWords(), config.approxMinBrandLength())) {
        continue;
      }
      double score = typeWeight(m, label, m.labelIndex() == registrable) * rankWeight(brand);
      NameWords.Around around = words.around(m, label, brand);
      if (isSuppressed(brand, NameWords.classOf(m, around.inside()))) {
        continue;
      }
      if (around.inside()) {
        score *= config.insideWordFactor();
      }
      if (around.keyword() || keywords.stream().anyMatch(k -> k.countsFor(m, brand))) {
        score += config.keywordBonus();
      }
      scores[i] = score + hyphenBonus;
    }
    return scores;
  }

  /** The class of one of a name's matches. */
  public MatchClass matchClass(NormalizedName n, Match m) {
    String label = n.skeleton().split("\\.", -1)[m.labelIndex()];
    Brand brand = watchlist.brands().get(m.brandId());
    return NameWords.classOf(m, words.around(m, label, brand).inside());
  }

  private boolean isSuppressed(Brand brand, MatchClass c) {
    Set<MatchClass> classes = config.suppressed().get(brand.label());
    return classes != null && classes.contains(c);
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
}
