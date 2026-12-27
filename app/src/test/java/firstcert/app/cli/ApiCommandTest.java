package firstcert.app.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.core.match.BrandIndex;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ApiCommandTest {
  private static final Path WATCHLIST = Path.of("../data/watchlist/watchlist-v0.json");

  @Test
  void theIndexIsBuiltOnceAndThenRead(@TempDir Path dir) throws IOException {
    BrandIndex built = ApiCommand.index(WATCHLIST, dir);
    Path file = dir.resolve("watchlist-v0.fcix");
    assertTrue(Files.exists(file));
    FileTime longAgo = FileTime.fromMillis(0);
    Files.setLastModifiedTime(file, longAgo);

    BrandIndex read = ApiCommand.index(WATCHLIST, dir);
    assertEquals(longAgo, Files.getLastModifiedTime(file), "the file was written again");
    assertEquals(built.watchlist().brands(), read.watchlist().brands());

    // An index of an older format version, as an update leaves it behind, is replaced.
    byte[] old = Files.readAllBytes(file);
    old[7]--;
    Files.write(file, old);
    BrandIndex rebuilt = ApiCommand.index(WATCHLIST, dir);
    assertEquals(built.watchlist().brands(), rebuilt.watchlist().brands());
    assertEquals(old[7] + 1, Files.readAllBytes(file)[7]);
  }
}
