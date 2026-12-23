package firstcert.core.match;

import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** Real watchlists for tests; nothing here is a mock. */
final class TestWatchlists {
  // Test working directory is the core module.
  static final Path V0 = Path.of("../data/watchlist/watchlist-v0.json");

  private TestWatchlists() {}

  static Watchlist of(List<String> labels, String... trancoDomains) {
    List<Brand> brands = new ArrayList<>();
    for (String label : labels) {
      brands.add(new Brand(brands.size(), label, brands.size() + 1, 100));
    }
    long[] fingerprints =
        Stream.of(trancoDomains).mapToLong(Watchlist::fingerprint).sorted().distinct().toArray();
    return new Watchlist(brands, "TEST", "0".repeat(64), fingerprints);
  }
}
