package firstcert.app.fixtures;

import static firstcert.app.pipeline.PipelineFixtures.FROM;
import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static firstcert.app.pipeline.PipelineFixtures.TILE_FILES;
import static firstcert.app.pipeline.PipelineFixtures.TO;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.fixtures.LogCopier.Result;
import firstcert.ct.CtFetchException;
import firstcert.ct.HttpTileSource;
import firstcert.ct.LogEntry;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileClient.Body;
import firstcert.ct.TileNotFoundException;
import firstcert.ct.TileSource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.LongStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The committed tiles, served by one {@link FixtureServer} as if it were the log: data tiles
 * compressed and hash tiles not, like the real one.
 */
@SuppressWarnings("NullAway.Init") // set in serve
class LogCopierTest {
  private static final Path TILES = Path.of("../ct/src/test/resources/tiles/sycamore2027h1");

  @TempDir Path dir;

  private final HttpClient http = HttpClient.newHttpClient();
  private final TileClient client = new TileClient(http, Duration.ofSeconds(5), "test");
  private SavedLog origin;
  private SavedLog copy;
  private FixtureServer server;
  private URI base;
  private LogInfo log;

  @BeforeEach
  void serve() throws IOException {
    origin = new SavedLog(dir.resolve("origin/sycamore2027h1"));
    copy = new SavedLog(dir.resolve("copy/sycamore2027h1"));
    for (long tile = FROM; tile < TO; tile++) {
      String data = TileClient.dataTilePath(tile, 256);
      String hashes = TileClient.leafHashTilePath(tile);
      byte[] content = Files.readAllBytes(TILES.resolve(data));
      origin.write(data, new Body(gzip(content), true, content));
      content = Files.readAllBytes(TILES.resolve(hashes));
      origin.write(hashes, new Body(content, false, content));
    }
    byte[] checkpoint = Files.readAllBytes(TILES.resolve("checkpoint"));
    origin.write("checkpoint", new Body(checkpoint, false, checkpoint));
    server = FixtureServer.start(dir.resolve("origin"), 0);
    base = URI.create("http://localhost:" + server.port() + "/");
    log = LOG.readFrom(base.resolve("sycamore2027h1/"));
  }

  @AfterEach
  void stop() {
    server.close();
    http.close();
  }

  private static byte[] gzip(byte[] content) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(content);
    }
    return out.toByteArray();
  }

  private LogCopier copier(UnaryOperator<TileSource> patience) {
    return new LogCopier(client, log, copy, patience);
  }

  private HttpResponse<byte[]> get(String path) throws IOException, InterruptedException {
    return http.send(
        HttpRequest.newBuilder(base.resolve(path)).build(),
        HttpResponse.BodyHandlers.ofByteArray());
  }

  @Test
  void theCopyHasTheBytesOfTheLog() throws IOException {
    Result r = copier(s -> s).copy(FROM, TO, 3);
    assertEquals(TO - FROM, r.tiles());
    assertEquals(TO - FROM, r.fetched());
    long bytes = 0;
    for (long tile = FROM; tile < TO; tile++) {
      for (String path :
          List.of(TileClient.dataTilePath(tile, 256), TileClient.leafHashTilePath(tile))) {
        assertArrayEquals(
            origin.read(path).orElseThrow().raw(), copy.read(path).orElseThrow().raw());
        assertEquals(origin.read(path).orElseThrow().gzip(), copy.read(path).orElseThrow().gzip());
        bytes += copy.size(path);
      }
    }
    assertEquals(bytes, r.bytes());
  }

  @Test
  void anInterruptedCopyGoesOnWhereItStopped() throws IOException {
    TileSource[] real = new TileSource[1];
    LogCopier breaksOff =
        copier(s -> {
          real[0] = s;
          return (l, tile, width) -> {
            if (tile == FROM + 2) {
              throw new CtFetchException(CtFetchException.Reason.UNAVAILABLE, "gone");
            }
            return s.fetch(l, tile, width);
          };
        });
    assertThrows(IllegalStateException.class, () -> breaksOff.copy(FROM, TO, 1));
    assertEquals(2, copier(s -> s).size(FROM, TO).tiles());
    long before = server.dataTileRequests();
    assertEquals(TO - FROM - 2, copier(s -> s).copy(FROM, TO, 1).fetched());
    assertEquals(TO - FROM - 2, server.dataTileRequests() - before);
    assertEquals(0, copier(s -> s).copy(FROM, TO, 1).fetched());
    assertEquals(TO - FROM - 2, server.dataTileRequests() - before);
  }

  @Test
  void aHashTileOfOtherEntriesIsNotSaved() throws IOException {
    byte[] other = Files.readAllBytes(TILES.resolve(TileClient.leafHashTilePath(FROM + 1)));
    origin.write(TileClient.leafHashTilePath(FROM), new Body(other, false, other));
    CtFetchException e =
        assertThrows(CtFetchException.class, () -> copier(s -> s).copy(List.of(FROM)));
    assertEquals(CtFetchException.Reason.BAD_BODY, e.reason());
    assertEquals(0, copier(s -> s).size(FROM, TO).tiles());
  }

  @Test
  void theServerAnswersLikeTheLog() throws Exception {
    String path = TileClient.dataTilePath(FROM, 256);
    HttpResponse<byte[]> data = get("sycamore2027h1/" + path);
    assertEquals(200, data.statusCode());
    assertEquals("gzip", data.headers().firstValue("Content-Encoding").orElseThrow());
    assertEquals(
        "application/octet-stream", data.headers().firstValue("Content-Type").orElseThrow());
    assertArrayEquals(origin.read(path).orElseThrow().raw(), data.body());

    HttpResponse<byte[]> hashes = get("sycamore2027h1/" + TileClient.leafHashTilePath(FROM));
    assertTrue(hashes.headers().firstValue("Content-Encoding").isEmpty());
    assertEquals(8192, hashes.body().length);
    assertEquals(200, get("sycamore2027h1/checkpoint").statusCode());
    assertEquals(200, get("healthz").statusCode());
    assertEquals(
        "data_tile_requests 1\nnot_found 0\n",
        new String(get("stats").body(), StandardCharsets.UTF_8));
  }

  @Test
  void nothingButLogFilesCanBeRead() throws Exception {
    Files.writeString(dir.resolve("origin/sycamore2027h1/range.json"), "{}");
    Files.writeString(dir.resolve("secret"), "x");
    List<String> paths =
        List.of(
            "sycamore2027h1/range.json",
            "sycamore2027h1/checkpoint.gz",
            "sycamore2027h1/" + TileClient.dataTilePath(FROM, 256) + ".gz",
            "sycamore2027h1/" + TileClient.dataTilePath(1, 256),
            "sycamore2027h1/%2e%2e/%2e%2e/secret",
            "%2e%2e/secret",
            "other2027h1/checkpoint",
            "");
    for (String path : paths) {
      assertEquals(404, get(path).statusCode(), path);
    }
    assertEquals(paths.size(), server.notFound());
    HttpRequest post =
        HttpRequest.newBuilder(base.resolve("sycamore2027h1/checkpoint"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build();
    assertEquals(405, http.send(post, HttpResponse.BodyHandlers.discarding()).statusCode());
  }

  /** What FC_LOG_BASE_URL does: the log keeps its name, only the server is another one. */
  @Test
  void aWorkerReadsTheSameEntriesFromTheCopy() {
    TileSource source = HttpTileSource.at(client, base);
    for (long tile : LongStream.range(FROM, TO).toArray()) {
      List<LogEntry> expected = TILE_FILES.fetch(LOG, tile, 256).entries();
      List<LogEntry> read = source.fetch(LOG, tile, 256).entries();
      assertEquals(expected.size(), read.size());
      for (int i = 0; i < read.size(); i++) {
        assertEquals(expected.get(i).index(), read.get(i).index());
        assertArrayEquals(expected.get(i).leafHash(), read.get(i).leafHash());
      }
    }
    assertEquals(TO - FROM, server.dataTileRequests());
    assertThrows(TileNotFoundException.class, () -> source.fetch(LOG, 1, 256));
    assertFalse(LOG.monitoringPrefix().toString().contains("localhost"));
    assertThrows(
        IllegalArgumentException.class,
        () -> HttpTileSource.at(client, URI.create("http://localhost")));
  }
}
