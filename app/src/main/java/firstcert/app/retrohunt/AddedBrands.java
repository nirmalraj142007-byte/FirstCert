package firstcert.app.retrohunt;

import firstcert.core.match.BrandIndex;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Brands that came after a watchlist was frozen. They have a file of their own, outside {@code
 * data/watchlist/}: one {@code <id> <label>} per line, where the ids go on after those of the
 * watchlist without a gap, and lines that begin with {@code #}. New brands are only ever appended,
 * so that an id always means the same brand.
 */
public final class AddedBrands {
  /** As in {@link firstcert.core.watchlist.WatchlistBuilder}: what the index can find. */
  private static final Pattern LABEL = Pattern.compile("(?!xn--)[a-z0-9-]{5,24}");

  /** The last one of a watchlist. */
  private static final int TIER = 200_000;

  private final Watchlist all;
  private final Watchlist added;
  private final TrancoList tranco;

  private AddedBrands(Watchlist all, Watchlist added, TrancoList tranco) {
    this.all = all;
    this.added = added;
    this.tranco = tranco;
  }

  /**
   * Reads a file of added brands.
   *
   * @param tranco the list of the watchlist; gives the ranks. A brand without a listed domain ranks
   *     after all of them
   * @throws IllegalArgumentException if the file is malformed or has a brand of the watchlist
   */
  public static AddedBrands load(Path file, Watchlist base, TrancoList tranco) {
    tranco.requireListOf(base);
    List<String> labels = labels(file, base);
    Map<String, Integer> ranks = new HashMap<>();
    int[] last = {0};
    Set<String> wanted = Set.copyOf(labels);
    tranco.forEachRegistrable((domain, rank) -> {
      last[0] = Math.max(last[0], rank);
      String label = domain.substring(0, domain.indexOf('.'));
      if (wanted.contains(label)) {
        ranks.merge(label, rank, Math::min);
      }
    });
    List<Brand> all = new ArrayList<>(base.brands());
    List<Brand> added = new ArrayList<>();
    for (String label : labels) {
      int rank = ranks.getOrDefault(label, last[0] + 1);
      all.add(new Brand(all.size(), label, rank, TIER));
      added.add(new Brand(added.size(), label, rank, TIER));
    }
    return new AddedBrands(
        new Watchlist(all, base.trancoListId(), base.trancoFileSha256()),
        new Watchlist(added, base.trancoListId(), base.trancoFileSha256()),
        tranco);
  }

  private static List<String> labels(Path file, Watchlist base) {
    Set<String> known = new HashSet<>();
    base.brands().forEach(b -> known.add(b.label()));
    List<String> labels = new ArrayList<>();
    List<String> lines;
    try {
      lines = Files.readAllLines(file);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read added brands " + file, e);
    }
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i).strip();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      String[] parts = line.split("\\s+", -1);
      String id = Integer.toString(base.brands().size() + labels.size());
      check(parts.length == 2 && parts[0].equals(id), file, i, "expected '" + id + " <label>'");
      check(LABEL.matcher(parts[1]).matches(), file, i, "not a label of 5 to 24 characters");
      check(known.add(parts[1]), file, i, parts[1] + " is there already");
      labels.add(parts[1]);
    }
    check(!labels.isEmpty(), file, lines.size(), "no brands");
    return labels;
  }

  private static void check(boolean ok, Path file, int line, String message) {
    if (!ok) {
      throw new IllegalArgumentException(file + " line " + (line + 1) + ": " + message);
    }
  }

  /** The watchlist with the added brands at its end, as a full run would use it. */
  public Watchlist all() {
    return all;
  }

  /** The added brands alone, with ids from 0 on. */
  public Watchlist added() {
    return added;
  }

  /** The id of the first added brand in {@link #all}. */
  public int firstId() {
    return all.brands().size() - added.brands().size();
  }

  /** A new index of the added brands alone. */
  public BrandIndex buildIndex() {
    return BrandIndex.build(added, tranco);
  }
}
