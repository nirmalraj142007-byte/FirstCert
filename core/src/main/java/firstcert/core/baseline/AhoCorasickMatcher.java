package firstcert.core.baseline;

import com.hankcs.algorithm.AhoCorasickDoubleArrayTrie;
import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Baseline: an Aho-Corasick automaton from a library (hankcs double-array trie), built once over
 * all brands, so that a label is read once however many brands there are. Thread-safe.
 */
public final class AhoCorasickMatcher {
  private final AhoCorasickDoubleArrayTrie<Integer> trie = new AhoCorasickDoubleArrayTrie<>();
  private final Predicate<String> trancoDomain;

  /**
   * @param trancoDomain whether a registrable domain is on the Tranco list, e.g. {@code
   *     BrandIndex::isTrancoDomain}; a watchlist holds no listed domains
   */
  public AhoCorasickMatcher(Watchlist w, Predicate<String> trancoDomain) {
    this.trancoDomain = trancoDomain;
    TreeMap<String, Integer> brandIds = new TreeMap<>();
    for (Brand b : w.brands()) {
      brandIds.put(b.label(), b.id());
    }
    trie.build(brandIds);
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
      int labelIndex = i;
      trie.parseText(
          labels[i],
          (begin, end, brandId) -> {
            matches.add(new Match(brandId, labelIndex, begin, end, MatchType.EXACT, 0));
          });
    }
    return List.copyOf(matches);
  }
}
