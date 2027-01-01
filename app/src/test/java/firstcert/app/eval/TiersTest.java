package firstcert.app.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The frozen watchlist. */
@SuppressWarnings("NullAway.Init") // set by JUnit
class TiersTest {
  private static final Watchlist WATCHLIST =
      Watchlist.load(Path.of("../data/watchlist/watchlist-v1.json"));

  @TempDir Path dir;

  @Test
  void everyTierIsAPrefixOfTheNext() throws IOException {
    List<Path> files = Tiers.write(WATCHLIST, dir.resolve("tiers"));
    assertEquals(
        List.of("100.txt", "1000.txt", "10000.txt", "200000.txt"),
        files.stream().map(f -> f.getFileName().toString()).toList());
    String smaller = "";
    for (int i = 0; i < files.size(); i++) {
      String text = Files.readString(files.get(i));
      assertTrue(text.startsWith(smaller) && text.endsWith("\n"));
      List<String> ids = text.lines().toList();
      assertEquals(Tiers.SIZES.get(i), ids.size());
      assertEquals(ids.size(), new HashSet<>(ids).size());
      smaller = text;
    }
  }

  @Test
  void theBestRankedBrandsComeFirst() throws IOException {
    Path largest = Tiers.write(WATCHLIST, dir).getLast();
    int rank = 0;
    for (String id : Files.readAllLines(largest)) {
      Brand b = WATCHLIST.brands().get(Integer.parseInt(id));
      assertEquals(Integer.parseInt(id), b.id());
      assertTrue(b.trancoRank() >= rank, b.toString());
      rank = b.trancoRank();
    }
  }

  @Test
  void theCommittedFilesAreUpToDate() throws IOException {
    for (Path f : Tiers.write(WATCHLIST, dir)) {
      assertEquals(-1, Files.mismatch(f, Path.of("../eval/tiers").resolve(f.getFileName())));
    }
  }

  @Test
  void aSmallerWatchlistIsRefused() {
    Watchlist small = Watchlist.load(Path.of("../data/watchlist/watchlist-v0.json"));
    assertThrows(IllegalArgumentException.class, () -> Tiers.write(small, dir));
  }
}
