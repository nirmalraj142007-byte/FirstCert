package firstcert.core.score;

import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.score.MatchFeatures.Place;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The features of matches, the same for training and for scoring. Labels of a subdomain that are
 * service labels, such as www or cpanel, are ignored: no match and no keyword in them counts.
 * Thread-safe.
 */
public final class FeatureExtractor {
  private final NameWords words;
  private final Set<String> serviceLabels;
  private final Map<String, Set<MatchClass>> suppressed;
  private final Set<String> ordinaryWords;
  private final int approxMinBrandLength;
  private final Watchlist watchlist;

  FeatureExtractor(
      Set<String> keywords,
      Set<String> serviceLabels,
      Map<String, Set<MatchClass>> suppressed,
      Set<String> ordinaryWords,
      int approxMinBrandLength,
      Watchlist watchlist) {
    this.words = new NameWords(Set.copyOf(keywords));
    this.serviceLabels = Set.copyOf(serviceLabels);
    this.suppressed = suppressed;
    this.ordinaryWords = Set.copyOf(ordinaryWords);
    this.approxMinBrandLength = approxMinBrandLength;
    this.watchlist = watchlist;
  }

  /** With the word lists of a V1 configuration, for training. */
  public static FeatureExtractor forTraining(
      ScorerConfig lists, Path serviceLabels, Watchlist watchlist) {
    return new FeatureExtractor(
        lists.keywords(),
        WeightConfig.serviceLabels(serviceLabels),
        lists.suppressed(),
        lists.ordinaryWords(),
        lists.approxMinBrandLength(),
        watchlist);
  }

  /** With the word lists of a v2 configuration. */
  static FeatureExtractor of(WeightConfig config, Watchlist watchlist) {
    return new FeatureExtractor(
        config.keywords(),
        config.serviceLabels(),
        config.suppressed(),
        config.ordinaryWords(),
        config.approxMinBrandLength(),
        watchlist);
  }

  /** The features of each match, in their order; null for a match that is always ignored. */
  public @Nullable MatchFeatures[] of(NormalizedName n, List<Match> matches) {
    @Nullable MatchFeatures[] out = new MatchFeatures[matches.size()];
    if (out.length == 0) {
      return out;
    }
    int registrable = n.subdomainLabels().size();
    // The skeleton has the same labels as the ASCII form, so the suffix starts at the same label.
    String[] labels = Arrays.copyOf(n.skeleton().split("\\.", -1), registrable + 1);
    String suffix = n.registrable().substring(n.registrableLabel().length() + 1);
    List<NameWords.Keyword> keywords = new ArrayList<>();
    for (int i = 0; i < labels.length; i++) {
      if (!isService(labels, i)) {
        words.addKeywords(labels[i], i, keywords);
      }
    }
    for (int i = 0; i < out.length; i++) {
      Match m = matches.get(i);
      String label = labels[m.labelIndex()];
      Brand brand = watchlist.brands().get(m.brandId());
      if (isService(labels, m.labelIndex())
          || NameWords.isIgnored(m, label, brand, ordinaryWords, approxMinBrandLength)) {
        continue;
      }
      NameWords.Around around = words.around(m, label, brand);
      MatchClass c = NameWords.classOf(m, around.inside());
      Set<MatchClass> classes = suppressed.get(brand.label());
      out[i] =
          new MatchFeatures(
              m.brandId(),
              c,
              place(m, label, registrable),
              suffix,
              around.keyword() || keywords.stream().anyMatch(k -> k.countsFor(m, brand)),
              (int) label.chars().filter(x -> x >= '0' && x <= '9').count(),
              (int) label.chars().filter(x -> x == '-').count(),
              label.length(),
              classes != null && classes.contains(c));
    }
    return out;
  }

  private static Place place(Match m, String label, int registrable) {
    if (m.labelIndex() != registrable) {
      return Place.SUBDOMAIN;
    }
    return m.start() == 0 && m.end() == label.length() ? Place.WHOLE : Place.PART;
  }

  /** The registrable label, the last one, is never a service label. */
  private boolean isService(String[] labels, int i) {
    return i < labels.length - 1 && isServiceLabel(labels[i]);
  }

  boolean isServiceLabel(String subdomainLabel) {
    return serviceLabels.contains(subdomainLabel);
  }
}
