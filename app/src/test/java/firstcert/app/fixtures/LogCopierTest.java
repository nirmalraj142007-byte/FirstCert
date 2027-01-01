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
import firstcert.ct.LogFiles;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.MerkleTree;
import firstcert.ct.MerkleVerifier;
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
import java.util.Arrays;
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

  /** The partial tiles that the saved checkpoint needs; the fixtures need no other ones. */
  private static final List<String> HIGHER =
      List.of(
          "tile/0/x007/x600/370.p/129",
          "tile/1/x029/688.p/242",
          "tile/2/115.p/248",
          "tile/3/000.p/115");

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
    for (String path : HIGHER) {
      byte[] content = Files.readAllBytes(TILES.resolve(path));
      origin.write(path, new Body(content, false, content));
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

  private void saveWithoutHigherTiles() throws IOException {
    copier(s -> s).copy(FROM, TO, 3);
    byte[] checkpoint = Files.readAllBytes(TILES.resolve("checkpoint"));
    copy.write("checkpoint", new Body(checkpoint, false, checkpoint));
  }

  @Test
  void hashTilesAreAddedWithoutLoadingDataAgain() throws IOException {
    saveWithoutHigherTiles();
    long before = server.dataTileRequests();
    assertEquals(HIGHER.size(), copier(s -> s).copyHashTiles(FROM, TO));
    for (String path : HIGHER) {
      assertArrayEquals(
          Files.readAllBytes(TILES.resolve(path)), copy.content(path).orElseThrow(), path);
    }
    assertEquals(0, copier(s -> s).copyHashTiles(FROM, TO));
    assertEquals(before, server.dataTileRequests());
  }

  /** The log has grown and deleted the partial tile; the full one begins with the same hashes. */
  @Test
  void aDeletedPartialTileIsTakenFromTheFullOne() throws IOException {
    saveWithoutHigherTiles();
    String partial = HIGHER.get(1);
    String full = partial.substring(0, partial.indexOf(".p/"));
    byte[] hashes = Files.readAllBytes(TILES.resolve(partial));
    byte[] grown = Arrays.copyOf(hashes, 8192);
    origin.write(full, new Body(grown, false, grown));
    Files.delete(dir.resolve("origin/sycamore2027h1").resolve(partial));
    assertEquals(HIGHER.size(), copier(s -> s).copyHashTiles(FROM, TO));
    assertArrayEquals(grown, copy.content(full).orElseThrow());
    assertTrue(copy.content(partial).isEmpty());

    // What is read from the copy afterwards needs no more than that.
    LogFiles files = SavedLog.filesIn(dir.resolve("copy"));
    MerkleVerifier verifier = new MerkleVerifier(files.checkpoint(LOG), files, LOG);
    byte[] leaves = files.read(LOG, TileClient.leafHashTilePath(FROM));
    assertTrue(verifier.verify(FROM, MerkleTree.tileRoot(leaves)).ok());
  }

  @Test
  void hashTilesThatProveNothingAreNotSaved() throws IOException {
    saveWithoutHigherTiles();
    byte[] wrong = Files.readAllBytes(TILES.resolve(HIGHER.get(2)));
    wrong[0] ^= 1;
    origin.write(HIGHER.get(2), new Body(wrong, false, wrong));
    assertThrows(CtFetchException.class, () -> copier(s -> s).copyHashTiles(FROM, TO));
    for (String path : HIGHER) {
      assertTrue(copy.content(path).isEmpty(), path);
    }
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
