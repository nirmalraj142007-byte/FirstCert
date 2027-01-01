package firstcert.app.retrohunt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AddedBrandsTest {
  private static final Path JSON = Path.of("../data/watchlist/watchlist-v0.json");
  private static final Watchlist BASE = Watchlist.load(JSON);
  private static final TrancoList TRANCO = TrancoList.read(BASE.trancoFile(JSON));

  private final Path dir;

  AddedBrandsTest(@TempDir Path dir) {
    this.dir = dir;
  }

  private AddedBrands load(String content) throws IOException {
    return AddedBrands.load(Files.writeString(dir.resolve("added.txt"), content), BASE, TRANCO);
  }

  @Test
  void theIdsGoOnAfterTheWatchlist() throws IOException {
    AddedBrands a = load("# why\n10000 friends\n\n10001 no-such-brand-x1\n");
    assertEquals(10_000, a.firstId());
    assertEquals(BASE.brands(), a.all().brands().subList(0, 10_000));
    List<Brand> added = a.added().brands();
    assertEquals(List.of("friends", "no-such-brand-x1"), added.stream().map(Brand::label).toList());
    assertEquals(List.of(0, 1), added.stream().map(Brand::id).toList());
    assertEquals(10_001, a.all().brands().getLast().id());
    assertEquals(added.getFirst().trancoRank(), a.all().brands().get(10_000).trancoRank());
    // Not in the list: after all that are.
    assertTrue(added.getFirst().trancoRank() < added.getLast().trancoRank());
  }

  @Test
  void anotherListIsAnotherWatchlist() throws IOException {
    String one = sha("10000 friends");
    assertEquals(one, sha("10000 friends\n# a comment changes nothing"));
    assertTrue(!one.equals(sha("10000 friendz")));
  }

  private String sha(String content) throws IOException {
    return HexFormat.of().formatHex(load(content).all().sha256());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "# nothing",
        "10001 friends",
        "9999 friends",
        "10000",
        "10000 friends x",
        "10000 Friends",
        "10000 four",
        "10000 xn--friends-x1",
        "10000 friends\n10001 friends",
        "10000 friends\n10000 contacts",
        "10000 paypal",
        "10000 abcdefghijklmnopqrstuvwxy"
      })
  void refusesWhatIsMalformed(String content) {
    assertThrows(IllegalArgumentException.class, () -> load(content));
  }
}
