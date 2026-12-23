package firstcert.core.watchlist;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Picks the brands to protect from a Tranco list. */
public final class WatchlistBuilder {
  private static final Pattern LABEL = Pattern.compile("[a-z0-9-]{5,24}");
  private static final int[] TIERS = {100, 1_000, 10_000, 200_000};
  private static final int MAX_LIMIT = TIERS[TIERS.length - 1];
  private static final String STOPWORDS = "/watchlist/stopwords.txt";

  private WatchlistBuilder() {}

  /**
   * The {@code limit} best-ranked registrable labels of 5 to 24 characters that are neither
   * stopwords nor punycode. Punycode labels ({@code xn--}) never equal a skeleton, so they could
   * never match.
   */
  public static Watchlist build(Path trancoCsvGz, String listId, int limit, Set<String> stopwords) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new IllegalArgumentException("limit must be 1 to " + MAX_LIMIT + ", got " + limit);
    }
    TrancoList list = TrancoList.read(trancoCsvGz);
    Map<String, Integer> bestRank = new HashMap<>();
    list.forEachRegistrable((domain, rank) -> {
      String label = domain.parts().getFirst();
      if (LABEL.matcher(label).matches()
          && !label.startsWith("xn--")
          && !stopwords.contains(label)) {
        bestRank.merge(label, rank, Math::min);
      }
    });
    List<Map.Entry<String, Integer>> best =
        bestRank.entrySet().stream()
            .sorted(
                Map.Entry.<String, Integer>comparingByValue()
                    .thenComparing(Map.Entry.comparingByKey(Comparator.naturalOrder())))
            .limit(limit)
            .toList();
    List<Brand> brands = new ArrayList<>(best.size());
    for (Map.Entry<String, Integer> e : best) {
      int id = brands.size();
      brands.add(new Brand(id, e.getKey(), e.getValue(), tier(id + 1)));
    }
    return new Watchlist(brands, listId, list.fileSha256(), list.fingerprints());
  }

  /** The common English words that ship with FirstCert. */
  public static Set<String> defaultStopwords() {
    try (InputStream in = WatchlistBuilder.class.getResourceAsStream(STOPWORDS)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + STOPWORDS);
      }
      return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))
          .lines()
          .map(String::strip)
          .filter(l -> !l.isEmpty() && !l.startsWith("#"))
          .collect(Collectors.toUnmodifiableSet());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + STOPWORDS, e);
    }
  }

  private static int tier(int position) {
    for (int t : TIERS) {
      if (position <= t) {
        return t;
      }
    }
    throw new IllegalArgumentException("position " + position);
  }
}
