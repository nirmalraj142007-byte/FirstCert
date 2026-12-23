package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TileSourceTest {
  private static final Path ROOT = Path.of("src/test/resources/tiles");
  private static final long TILE = Fixtures.FULL_TILES.getFirst();

  private final TileSource files = new FileTileSource(ROOT);

  /** The same bytes over HTTP and from disk give the same entries, with the right log indexes. */
  @Test
  void bothSourcesGiveTheSameTile() throws IOException {
    HttpServer server =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        exchange -> {
          byte[] body = Files.readAllBytes(Path.of(ROOT + exchange.getRequestURI().getPath()));
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    try (HttpClient http = HttpClient.newHttpClient()) {
      LogInfo log = log("http://localhost:" + server.getAddress().getPort() + "/sycamore2027h1/");
      TileSource web = new HttpTileSource(new TileClient(http, Duration.ofSeconds(5), "test"));
      assertSameTile(files.fetch(log, TILE, 256), web.fetch(log, TILE, 256), 256);
      long partial = Fixtures.PARTIAL_TILE;
      int width = Fixtures.PARTIAL_WIDTH;
      assertSameTile(files.fetch(log, partial, width), web.fetch(log, partial, width), width);
    } finally {
      server.stop(0);
    }
  }

  private static void assertSameTile(DecodedTile a, DecodedTile b, int width) {
    assertEquals(width, a.entries().size());
    assertEquals(width, b.entries().size());
    for (int i = 0; i < width; i++) {
      assertEquals(0, (a.entries().get(0).index() % 256));
      assertEquals(a.entries().get(0).index() + i, a.entries().get(i).index());
      assertEquals(a.entries().get(i).index(), b.entries().get(i).index());
      assertArrayEquals(a.entries().get(i).leafHash(), b.entries().get(i).leafHash());
    }
  }

  @Test
  void aMissingFileIsTileNotFound() {
    assertThrows(TileNotFoundException.class, () -> files.fetch(log("http://x/"), 1, 256));
  }

  @Test
  void anOversizedFileIsRefused(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("sycamore2027h1").resolve(TileClient.dataTilePath(1, 256));
    Files.createDirectories(file.getParent());
    Files.write(file, new byte[TileClient.MAX_BODY_BYTES + 1]);
    CtFetchException e =
        assertThrows(
            CtFetchException.class, () -> new FileTileSource(dir).fetch(log("http://x/"), 1, 256));
    assertEquals(CtFetchException.Reason.TOO_LARGE, e.reason());
  }

  private static LogInfo log(String prefix) {
    return new LogInfo(
        "op",
        "Let's Encrypt Sycamore2027h1",
        new byte[0],
        new byte[0],
        URI.create(prefix),
        Instant.MIN,
        Instant.MAX,
        "usable");
  }
}
