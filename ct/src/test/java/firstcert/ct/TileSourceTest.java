package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LeafDecoder.Rejected;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.MalformedEntryException.Reason;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Every case runs against saved files and a real HTTP server that serves the same files. */
@SuppressWarnings("NullAway.Init") // set in serveRoot
class TileSourceTest {
  private static final int HALF = 128;

  private static final byte[] TILE = Fixtures.dataTile(Fixtures.FULL_TILES.getFirst(), 256);
  private static final int[] STARTS = DecoderFuzzTest.entryStarts(TILE);

  @TempDir Path root;

  private final HttpClient http = HttpClient.newHttpClient();
  private HttpServer server;
  private LogInfo log;
  private List<TileSource> sources;

  @BeforeEach
  void serveRoot() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        exchange -> {
          Path file = Path.of(root + exchange.getRequestURI().getPath());
          if (Files.exists(file)) {
            byte[] body = Files.readAllBytes(file);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
          } else {
            exchange.sendResponseHeaders(404, -1);
          }
          exchange.close();
        });
    server.start();
    log =
        new LogInfo(
            "op",
            "Let's Encrypt Sycamore2027h1",
            new byte[0],
            new byte[0],
            "localhost",
            URI.create("http://localhost:" + server.getAddress().getPort() + "/sycamore2027h1/"),
            Instant.MIN,
            Instant.MAX,
            "usable");
    sources =
        List.of(
            new FileTileSource(root),
            new HttpTileSource(new TileClient(http, Duration.ofSeconds(5), "test")));
  }

  @AfterEach
  void stop() {
    server.stop(0);
    http.close();
  }

  @Test
  void aFullTile() throws IOException {
    save(3, 256, TILE);
    assertCompleteTile(3, 256, TILE);
  }

  @Test
  void aValidPartialTile() throws IOException {
    int width = Fixtures.PARTIAL_WIDTH;
    byte[] partial = Fixtures.dataTile(Fixtures.PARTIAL_TILE, width);
    save(3, width, partial);
    assertCompleteTile(3, width, partial);
  }

  private void assertCompleteTile(long tileIndex, int width, byte[] bytes) {
    List<LogEntry> expected = LeafDecoder.decode(bytes, tileIndex * 256, width).entries();
    for (TileSource source : sources) {
      DecodedTile d = source.fetch(log, tileIndex, width);
      assertEquals(List.of(), d.rejected());
      assertEquals(width, d.entries().size());
      for (int i = 0; i < width; i++) {
        assertEquals(tileIndex * 256 + i, d.entries().get(i).index());
        assertArrayEquals(expected.get(i).leafHash(), d.entries().get(i).leafHash());
      }
    }
  }

  @Test
  void aTileWithOneEntryRemovedIsAnError() throws IOException {
    save(3, 256, concat(slice(0, 100), slice(101, 256)));
    assertWrongCount(3, 256, 255);
  }

  @Test
  void aTileWithOneEntryTooManyIsAnError() throws IOException {
    save(3, 256, concat(TILE, slice(0, 1)));
    assertWrongCount(3, 256, 257);
  }

  @Test
  void aPartialTileOfAnotherWidthIsAnError() throws IOException {
    save(3, 100, slice(0, 101));
    assertWrongCount(3, 100, 101);
  }

  /** The surplus does not parse, but the tile was complete before it. */
  @Test
  void garbageAfterTheLastEntryIsAnError() throws IOException {
    save(3, 256, concat(TILE, new byte[] {1, 2, 3}));
    assertWrongCount(3, 256, 257);
  }

  @Test
  void aTileCorruptedHalfwayRejectsAllRemainingEntries() throws IOException {
    byte[] badType = TILE.clone();
    badType[STARTS[HALF] + 9] = 7;
    save(3, 256, badType);
    assertSecondHalfRejected(3, Reason.BAD_ENTRY_TYPE);

    save(4, 256, Arrays.copyOf(TILE, STARTS[HALF] + 20));
    assertSecondHalfRejected(4, Reason.TRUNCATED);
  }

  private void assertSecondHalfRejected(long tileIndex, Reason reason) {
    for (TileSource source : sources) {
      DecodedTile d = source.fetch(log, tileIndex, 256);
      assertEquals(HALF, d.entries().size());
      assertEquals(
          List.of(new Rejected(reason, STARTS[HALF], tileIndex * 256 + HALF, 256 - HALF)),
          d.rejected());
    }
  }

  private void assertWrongCount(long tileIndex, int expected, long actual) {
    for (TileSource source : sources) {
      TileEntryCountException e =
          assertThrows(TileEntryCountException.class, () -> source.fetch(log, tileIndex, expected));
      assertEquals(CtFetchException.Reason.WRONG_ENTRY_COUNT, e.reason());
      assertEquals("sycamore2027h1", e.log());
      assertEquals(tileIndex, e.tileIndex());
      assertEquals(expected, e.expected());
      assertEquals(actual, e.actual());
      assertEquals(
          "WRONG_ENTRY_COUNT: tile "
              + tileIndex
              + " of sycamore2027h1 has "
              + actual
              + " entries, expected "
              + expected,
          e.getMessage());
    }
  }

  @Test
  void aMissingTileIsTileNotFound() {
    for (TileSource source : sources) {
      assertThrows(TileNotFoundException.class, () -> source.fetch(log, 1, 256));
    }
  }

  @Test
  void anOversizedTileIsRefused() throws IOException {
    save(1, 256, new byte[TileClient.MAX_BODY_BYTES + 1]);
    for (TileSource source : sources) {
      CtFetchException e = assertThrows(CtFetchException.class, () -> source.fetch(log, 1, 256));
      assertEquals(CtFetchException.Reason.TOO_LARGE, e.reason());
    }
  }

  private void save(long tileIndex, int width, byte[] tile) throws IOException {
    Path file = root.resolve("sycamore2027h1").resolve(TileClient.dataTilePath(tileIndex, width));
    Files.createDirectories(file.getParent());
    Files.write(file, tile);
  }

  /** The bytes of entries {@code from} (inclusive) to {@code to} (exclusive) of {@link #TILE}. */
  private static byte[] slice(int from, int to) {
    return Arrays.copyOfRange(TILE, STARTS[from], to == 256 ? TILE.length : STARTS[to]);
  }

  private static byte[] concat(byte[] a, byte[] b) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(a);
    out.writeBytes(b);
    return out.toByteArray();
  }
}
