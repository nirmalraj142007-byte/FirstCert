package firstcert.bench;

import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import firstcert.core.watchlist.WatchlistBuilder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Watchlists of any size from the pinned Tranco list. */
final class BenchWatchlists {
  private static final String TRANCO_ID = "382KL";

  /** What {@link WatchlistBuilder} gives at most. It is frozen, so more brands are added here. */
  private static final int BUILDER_LIMIT = 200_000;

  private static final Pattern LABEL = Pattern.compile("[a-z0-9-]{5,24}");

  private BenchWatchlists() {}

  /**
   * @param root the root of the repository
   */
  static TrancoList tranco(Path root) {
    return TrancoList.read(file(root));
  }

  private static Path file(Path root) {
    return root.resolve("data").resolve("tranco").resolve(TRANCO_ID + ".csv.gz");
  }

  /**
   * The best-ranked brands. Up to 200,000 it is exactly the list of {@link WatchlistBuilder}; the
   * ones after that follow the same rule. Of the million listed domains fewer than a million give a
   * brand, so a list can be shorter than asked for.
   */
  static Watchlist build(Path root, TrancoList tranco, int limit) {
    Set<String> stopwords = WatchlistBuilder.defaultStopwords();
    Watchlist first =
        WatchlistBuilder.build(file(root), TRANCO_ID, Math.min(limit, BUILDER_LIMIT), stopwords);
    if (limit <= BUILDER_LIMIT) {
      if (first.brands().size() != limit) {
        throw new IllegalStateException("only " + first.brands().size() + " brands in the list");
      }
      return first;
    }
    Map<String, Integer> bestRank = new HashMap<>();
    tranco.forEachRegistrable((domain, rank) -> {
      String label = domain.substring(0, domain.indexOf('.'));
      if (LABEL.matcher(label).matches()
          && !label.startsWith("xn--")
          && !stopwords.contains(label)) {
        bestRank.merge(label, rank, Math::min);
      }
    });
    List<Map.Entry<String, Integer>> ranked =
        bestRank.entrySet().stream()
            .sorted(
                Map.Entry.<String, Integer>comparingByValue()
                    .thenComparing(Map.Entry.comparingByKey()))
            .limit(limit)
            .toList();
    List<Brand> brands = new ArrayList<>(first.brands());
    for (int i = 0; i < ranked.size(); i++) {
      String label = ranked.get(i).getKey();
      if (i >= brands.size()) {
        brands.add(new Brand(i, label, ranked.get(i).getValue(), BUILDER_LIMIT));
      } else if (!brands.get(i).label().equals(label)) {
        throw new IllegalStateException("another rule than WatchlistBuilder at " + label);
      }
    }
    return new Watchlist(brands, TRANCO_ID, first.trancoFileSha256());
  }
}
