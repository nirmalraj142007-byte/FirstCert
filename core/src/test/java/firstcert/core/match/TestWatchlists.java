package firstcert.core.match;

import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/** Real watchlists and Tranco lists for tests; nothing here is a mock. */
public final class TestWatchlists {
  // Test working directory is the core module.
  private static final Path V0_JSON = Path.of("../data/watchlist/watchlist-v0.json");

  private TestWatchlists() {}

  /** The committed 10,000 brands. */
  static Watchlist v0() {
    return Watchlist.load(V0_JSON);
  }

  /** The committed Tranco list of {@link #v0}. */
  static TrancoList v0List() {
    return TrancoList.read(v0().trancoFile(V0_JSON));
  }

  public static Watchlist of(List<String> labels) {
    return of(labels, "0".repeat(64));
  }

  /** An index built the normal way from these brands and a list file with these domains. */
  static BrandIndex index(List<String> labels, String... trancoDomains) {
    TrancoList list = list(trancoDomains);
    return BrandIndex.build(of(labels, list.fileSha256()), list);
  }

  public static TrancoList list(String... domains) {
    try {
      Path file = Files.createTempFile("tranco", ".csv.gz");
      try {
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
          for (int i = 0; i < domains.length; i++) {
            out.write(((i + 1) + "," + domains[i] + "\r\n").getBytes(StandardCharsets.UTF_8));
          }
        }
        return TrancoList.read(file);
      } finally {
        Files.delete(file);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Watchlist of(List<String> labels, String trancoFileSha256) {
    List<Brand> brands = new ArrayList<>();
    for (String label : labels) {
      brands.add(new Brand(brands.size(), label, brands.size() + 1, 100));
    }
    return new Watchlist(brands, "TEST", trancoFileSha256);
  }
}
