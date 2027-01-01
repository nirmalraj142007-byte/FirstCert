package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import firstcert.ct.LogList.LogInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** TileClient against a local JDK HttpServer that serves the fixture tree. */
class TileClientTest {
  private HttpServer server;
  private TileClient client;
  private LogInfo log;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/log/", this::serveFixture);
    server.createContext("/status/", TileClientTest::serveStatus);
    server.createContext("/big/", ex -> respond(ex, 200, new byte[TileClient.MAX_BODY_BYTES + 1]));
    server.createContext(
        "/bomb/",
        ex -> {
          ex.getResponseHeaders().add("Content-Encoding", "gzip");
          respond(ex, 200, gzip(new byte[TileClient.MAX_BODY_BYTES + 1]));
        });
    server.createContext(
        "/slow/",
        ex -> {
          try {
            Thread.sleep(2_000);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          respond(ex, 200, new byte[0]);
        });
    server.start();
    client =
        new TileClient(
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
            Duration.ofMillis(500),
            TileClient.userAgent("test"));
    log = logAt("/log/");
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private LogInfo logAt(String path) {
    URI prefix = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    return new LogInfo(
        "Test",
        "Test Log",
        new byte[32],
        new byte[0],
        "localhost",
        prefix,
        Instant.MIN,
        Instant.MAX,
        "usable");
  }

  private void serveFixture(HttpExchange ex) throws IOException {
    String path = ex.getRequestURI().getPath().substring("/log/".length());
    byte[] body;
    try {
      body = Fixtures.bytes(path);
    } catch (IllegalStateException missing) {
      respond(ex, 404, new byte[0]);
      return;
    }
    String ua = ex.getRequestHeaders().getFirst("User-Agent");
    if (ua == null || !ua.startsWith("firstcert/test (+https://github.com/")) {
      respond(ex, 400, new byte[0]);
      return;
    }
    String accept = ex.getRequestHeaders().getFirst("Accept-Encoding");
    if (path.startsWith("tile/data/") && accept != null && accept.contains("gzip")) {
      ex.getResponseHeaders().add("Content-Encoding", "gzip");
      body = gzip(body);
    }
    respond(ex, 200, body);
  }

  private static void serveStatus(HttpExchange ex) throws IOException {
    String[] parts = ex.getRequestURI().getPath().split("/", -1);
    int status = Integer.parseInt(parts[2]);
    if (status == 429) {
      ex.getResponseHeaders().add("Retry-After", "7");
    }
    if (status == 302) {
      ex.getResponseHeaders().add("Location", "http://127.0.0.1/");
    }
    respond(ex, status, new byte[0]);
  }

  private static void respond(HttpExchange ex, int status, byte[] body) throws IOException {
    ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(body);
    }
  }

  private static byte[] gzip(byte[] b) throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
      gz.write(b);
    }
    return bos.toByteArray();
  }

  @Test
  void fetchesCheckpointAndGzippedTiles() {
    byte[] checkpoint = client.fetch(log, TileClient.CHECKPOINT).content();
    assertArrayEquals(Fixtures.bytes("checkpoint"), checkpoint);
    long t = Fixtures.FULL_TILES.get(0);
    assertArrayEquals(Fixtures.dataTile(t, 256), client.fetchDataTile(log, t, 256));
    assertArrayEquals(
        Fixtures.dataTile(Fixtures.PARTIAL_TILE, Fixtures.PARTIAL_WIDTH),
        client.fetchDataTile(log, Fixtures.PARTIAL_TILE, Fixtures.PARTIAL_WIDTH));
  }

  @Test
  void missingTileIsNotFound() {
    assertThrows(TileNotFoundException.class, () -> client.fetchDataTile(log, 1, 256));
  }

  @Test
  void rateLimitCarriesRetryAfter() {
    LogUnavailableException e =
        assertThrows(
            LogUnavailableException.class,
            () -> client.fetch(logAt("/status/429/"), TileClient.CHECKPOINT));
    assertEquals(429, e.status());
    assertEquals(Optional.of(Duration.ofSeconds(7)), e.retryAfter());
  }

  @Test
  void serverErrorIsUnavailable() {
    LogUnavailableException e =
        assertThrows(
            LogUnavailableException.class,
            () -> client.fetch(logAt("/status/503/"), TileClient.CHECKPOINT));
    assertEquals(503, e.status());
    assertEquals(Optional.empty(), e.retryAfter());
  }

  @Test
  void redirectIsUnexpected() {
    CtFetchException e =
        assertThrows(
            CtFetchException.class,
            () -> client.fetch(logAt("/status/302/"), TileClient.CHECKPOINT));
    assertEquals(CtFetchException.Reason.UNEXPECTED_STATUS, e.reason());
  }

  /** What it means depends on the size of the signed tree, which the client does not know. */
  @Test
  void forbiddenIsNeitherMissingNorUnavailable() {
    ForbiddenException e =
        assertThrows(
            ForbiddenException.class,
            () -> client.fetch(logAt("/status/403/"), TileClient.CHECKPOINT));
    assertEquals(CtFetchException.Reason.FORBIDDEN, e.reason());
    assertEquals(Optional.empty(), e.retryAfter());
  }

  @Test
  void timeoutIsUnavailableWithStatusZero() {
    LogUnavailableException e =
        assertThrows(
            LogUnavailableException.class,
            () -> client.fetch(logAt("/slow/"), TileClient.CHECKPOINT));
    assertEquals(0, e.status());
  }

  @Test
  void bodiesOverTwoMebibytesAreRejected() {
    CtFetchException big =
        assertThrows(CtFetchException.class, () -> client.fetchDataTile(logAt("/big/"), 0, 256));
    assertEquals(CtFetchException.Reason.TOO_LARGE, big.reason());
    CtFetchException bomb =
        assertThrows(CtFetchException.class, () -> client.fetchDataTile(logAt("/bomb/"), 0, 256));
    assertEquals(CtFetchException.Reason.TOO_LARGE, bomb.reason());
  }

  @Test
  void retryAfterParsesSecondsAndDates() {
    assertEquals(Optional.of(Duration.ofSeconds(3)), TileClient.retryAfter(Optional.of("3")));
    assertEquals(Optional.empty(), TileClient.retryAfter(Optional.of("soon")));
    assertEquals(
        Optional.of(Duration.ZERO),
        TileClient.retryAfter(Optional.of("Wed, 21 Oct 2015 07:28:00 GMT")));
  }
}
