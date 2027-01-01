package firstcert.bench;

import firstcert.core.match.BrandIndex;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.openjdk.jol.info.GraphLayout;
import org.openjdk.jol.info.GraphStats;

/**
 * Memory of the brand index, with its watchlist, and of two hash maps with the same delete-keys,
 * which hold nothing else. Started by {@code scripts/jol_report.py}, once without and once with
 * {@code -XX:+UseCompactObjectHeaders}; prints a line of CSV for each.
 *
 * <p>The sizes are those of {@link GraphStats}, which walks the same objects as {@link GraphLayout}
 * but keeps no record of each: a map of 200,000 brands has over 30 million. Both are compared at
 * the smallest size.
 */
public final class JolReport {
  private static final int[] SIZES = {1_000, 10_000, 100_000, 200_000, 1_000_000};

  /** The maps are not even tried above it: 7.6 GB, the memory of this machine, is too little. */
  private static final int MOST_IN_MAP = 200_000;

  /** Shorter brands have keys with one deletion, others with up to two, as in the index. */
  private static final int LONG_BRAND = 10;

  private JolReport() {}

  /**
   * Measures every size.
   *
   * @param args the root of the repository
   */
  public static void main(String[] args) {
    Path root = Path.of(args[0]);
    boolean compact =
        ManagementFactory.getRuntimeMXBean()
            .getInputArguments()
            .contains("-XX:+UseCompactObjectHeaders");
    TrancoList tranco = BenchWatchlists.tranco(root);
    for (int size : SIZES) {
      Watchlist w = BenchWatchlists.build(root, tranco, size);
      int brands = w.brands().size();
      int keys = index(w, tranco, size, compact);
      if (size > MOST_IN_MAP) {
        String why = "not measured: does not fit into the 7.6 GB of this machine";
        print("hashmap_int_array", size, brands, null, compact, why);
        print("hashmap_list", size, brands, null, compact, why);
        continue;
      }
      map("hashmap_int_array", size, brands, keys, compact, () -> intArrays(w));
      map("hashmap_list", size, brands, keys, compact, () -> lists(w));
    }
  }

  /** Returns the number of delete-keys. */
  private static int index(Watchlist w, TrancoList tranco, int size, boolean compact) {
    BrandIndex index = BrandIndex.build(w, tranco);
    print("brand_index", size, w.brands().size(), measure(index, size), compact, "");
    return index.stats().deleteKeys();
  }

  private static void map(
      String name, int size, int brands, int keys, boolean compact, Supplier<Map<String, ?>> make) {
    try {
      Map<String, ?> map = make.get();
      // The index takes two keys with the same fingerprint in the same place for one.
      if (map.size() < keys || map.size() > keys + keys / 1_000 + 1) {
        throw new IllegalStateException(map.size() + " keys, the index has " + keys);
      }
      print(name, size, brands, measure(map, size), compact, "");
    } catch (OutOfMemoryError e) {
      long heap = Runtime.getRuntime().maxMemory() >> 20;
      String why = "not measured: does not fit into a heap of " + heap + " MiB";
      print(name, size, brands, null, compact, why);
    }
  }

  private static GraphStats measure(Object root, int size) {
    GraphStats stats = GraphStats.parseInstance(root);
    if (size == SIZES[0] && stats.totalSize() != GraphLayout.parseInstance(root).totalSize()) {
      throw new IllegalStateException("GraphStats and GraphLayout differ");
    }
    return stats;
  }

  private static void print(
      String structure,
      int size,
      int brands,
      @Nullable GraphStats stats,
      boolean compact,
      String note) {
    System.out.printf(
        Locale.ROOT,
        "%s,%d,%d,%s,%s,%s,%b,%s%n",
        structure,
        size,
        brands,
        stats == null ? "" : stats.totalSize(),
        stats == null
            ? ""
            : String.format(Locale.ROOT, "%.1f", (double) stats.totalSize() / brands),
        stats == null ? "" : stats.totalCount(),
        compact,
        note);
  }

  private static Map<String, int[]> intArrays(Watchlist w) {
    Map<String, int[]> map = new HashMap<>();
    for (Brand b : w.brands()) {
      for (String key : deleteKeys(b.label())) {
        map.merge(
            key,
            new int[] {b.id()},
            (old, one) -> {
              int[] longer = Arrays.copyOf(old, old.length + 1);
              longer[old.length] = one[0];
              return longer;
            });
      }
    }
    return map;
  }

  /** Lists with room for one brand, as most keys have only one; the usual ten would cost more. */
  private static Map<String, List<Integer>> lists(Watchlist w) {
    Map<String, List<Integer>> map = new HashMap<>();
    for (Brand b : w.brands()) {
      for (String key : deleteKeys(b.label())) {
        map.computeIfAbsent(key, k -> new ArrayList<>(1)).add(b.id());
      }
    }
    return map;
  }

  /** The label, and everything it gives by deleting one character or, if it is long, two. */
  private static Set<String> deleteKeys(String label) {
    Set<String> keys = new HashSet<>();
    keys.add(label);
    for (int i = 0; i < label.length(); i++) {
      String once = label.substring(0, i) + label.substring(i + 1);
      keys.add(once);
      for (int j = i; label.length() >= LONG_BRAND && j < once.length(); j++) {
        keys.add(once.substring(0, j) + once.substring(j + 1));
      }
    }
    return keys;
  }
}
