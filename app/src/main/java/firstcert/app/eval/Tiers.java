package firstcert.app.eval;

import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Watchlists of growing size for the comparison of speed and alerts: the ids of the best-ranked 100
 * to 200,000 brands, one per line in the order of their rank. So every file begins with all of the
 * next smaller one.
 */
public final class Tiers {
  public static final List<Integer> SIZES = List.of(100, 1_000, 10_000, 200_000);

  private Tiers() {}

  /**
   * Writes {@code <size>.txt} for each of {@link #SIZES}.
   *
   * @return the files, in that order
   * @throws IllegalArgumentException if the watchlist has fewer brands than the largest tier
   */
  public static List<Path> write(Watchlist watchlist, Path dir) throws IOException {
    List<Brand> brands = new ArrayList<>(watchlist.brands());
    if (brands.size() < SIZES.getLast()) {
      throw new IllegalArgumentException(
          "the tiers need " + SIZES.getLast() + " brands, the watchlist has " + brands.size());
    }
    brands.sort(Comparator.comparingInt(Brand::trancoRank).thenComparingInt(Brand::id));
    Files.createDirectories(dir);
    List<Path> files = new ArrayList<>();
    for (int size : SIZES) {
      StringBuilder ids = new StringBuilder();
      for (Brand b : brands.subList(0, size)) {
        ids.append(b.id()).append('\n');
      }
      files.add(
          Files.writeString(dir.resolve(size + ".txt"), ids.toString(), StandardCharsets.UTF_8));
    }
    return files;
  }
}
