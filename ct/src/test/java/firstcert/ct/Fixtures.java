package firstcert.ct;

import firstcert.ct.LogList.LogInfo;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Real tiles from Let's Encrypt Sycamore2027h1, stored with the server's path layout. */
final class Fixtures {
  static final String LOG = "sycamore2027h1";

  /** Full data tiles saved under tile/data/. */
  static final List<Long> FULL_TILES = List.of(7600365L, 7600366L, 7600367L, 7600368L, 7600369L);

  /** The partial tile of the saved checkpoint: tree size 1945694849 = 7600370 * 256 + 129. */
  static final long PARTIAL_TILE = 7600370L;

  static final int PARTIAL_WIDTH = 129;

  /** As in the committed log list, with the log's real key. */
  static final LogInfo INFO = info();

  /** The saved files; asking for another one ends like a 404. */
  static final LogFiles FILES =
      (log, path) -> {
        try {
          return bytes(path);
        } catch (IllegalStateException e) {
          throw new TileNotFoundException(path);
        }
      };

  private Fixtures() {}

  private static LogInfo info() {
    try (InputStream in = Files.newInputStream(Path.of("../data/ct/log_list.json"))) {
      return LogList.byName(LogList.parse(in), LOG);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static byte[] bytes(String path) {
    String resource = "/tiles/" + LOG + "/" + path;
    try (InputStream in = Fixtures.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + resource);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static String checkpoint() {
    return new String(bytes("checkpoint"), StandardCharsets.UTF_8);
  }

  static byte[] dataTile(long index, int width) {
    return bytes(TileClient.dataTilePath(index, width));
  }

  /** Level-0 hash tile: the log's own leaf hashes for the same entries. */
  static byte[] hashTile(long index, int width) {
    return bytes(TileClient.dataTilePath(index, width).replace("tile/data/", "tile/0/"));
  }
}
