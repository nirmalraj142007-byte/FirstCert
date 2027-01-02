package firstcert.app.fixtures;

import static firstcert.app.pipeline.PipelineFixtures.FROM;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.pipeline.PipelineFixtures;
import firstcert.ct.TileClient;
import firstcert.ct.TileClient.Body;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What {@link FixtureServer} does wrong on purpose. */
class FixtureServerFaultsTest {
  private static final String TILE = "sycamore2027h1/" + TileClient.dataTilePath(FROM, 256);
  private static final String NEXT = "sycamore2027h1/" + TileClient.dataTilePath(FROM + 1, 256);

  private final HttpClient http = HttpClient.newHttpClient();

  @AfterEach
  void close() {
    http.close();
  }

  private static FixtureServer serve(
      double failRate, Duration latency, Duration after, Duration outage) {
    return FixtureServer.start(
        PipelineFixtures.ROOT, null, 0, new Faults(failRate, latency, after, outage, 7));
  }

  private HttpResponse<byte[]> get(FixtureServer server, String path) throws Exception {
    URI uri = URI.create("http://localhost:" + server.port() + "/" + path);
    return http.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofByteArray());
  }

  private String stats(FixtureServer server) throws Exception {
    HttpResponse<byte[]> r = get(server, "stats");
    assertEquals(200, r.statusCode());
    assertEquals(200, get(server, "healthz").statusCode());
    return new String(r.body(), StandardCharsets.UTF_8);
  }

  private List<Integer> codes(FixtureServer server, int requests) throws Exception {
    List<Integer> codes = new ArrayList<>();
    for (int i = 0; i < requests; i++) {
      codes.add(get(server, TILE).statusCode());
    }
    return codes;
  }

  @Test
  void someRequestsFailAndServedTilesAreCountedApart() throws Exception {
    List<Integer> first;
    try (FixtureServer server = serve(0.2, Duration.ZERO, Duration.ZERO, Duration.ZERO)) {
      first = codes(server, 100);
      long failed = first.stream().filter(c -> c == 503).count();
      assertTrue(failed > 5 && failed < 40, failed + " failed");
      assertEquals(failed, server.dataTilesRefused());
      assertEquals(100 - failed, server.dataTilesServed());
      assertEquals(100, server.dataTileRequests());
      assertFalse(stats(server).contains("outage"));
    }
    try (FixtureServer server = serve(0.2, Duration.ZERO, Duration.ZERO, Duration.ZERO)) {
      assertEquals(first, codes(server, 100), "the same seed gives the same failures");
    }
  }

  @Test
  void aRefusalAsksForASecondAndTheServerItselfStaysUp() throws Exception {
    try (FixtureServer server = serve(1, Duration.ZERO, Duration.ZERO, Duration.ZERO)) {
      HttpResponse<byte[]> r = get(server, TILE);
      assertEquals(503, r.statusCode());
      assertEquals("1", r.headers().firstValue("Retry-After").orElseThrow());
      assertEquals(503, get(server, "sycamore2027h1/checkpoint").statusCode());
      for (int i = 0; i < 20; i++) {
        assertEquals(
            "data_tile_requests 1\ndata_tiles_served 0\ndata_tiles_refused 1\nnot_found 0\n",
            stats(server));
      }
    }
  }

  @Test
  void answersTakeTheirTimeButNotThoseOfTheServerItself() throws Exception {
    try (FixtureServer server = serve(0, Duration.ofSeconds(1), Duration.ZERO, Duration.ZERO)) {
      long start = System.nanoTime();
      assertEquals(200, get(server, TILE).statusCode());
      assertTrue(System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(1));
      start = System.nanoTime();
      stats(server);
      assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(900));
    }
  }

  @Test
  void theOutageBeginsSomeTimeAfterTheFirstTile() throws Exception {
    Duration second = Duration.ofSeconds(1);
    try (FixtureServer server = serve(0, Duration.ZERO, second, second)) {
      assertFalse(stats(server).contains("outage"), "nobody has asked for a tile yet");
      assertEquals(200, get(server, TILE).statusCode());
      String stats = stats(server);
      long begin = Long.parseLong(stats.replaceAll("(?s).*outage_begin_ms (\\d+).*", "$1"));
      assertTrue(stats.contains("outage_end_ms " + (begin + 1000) + "\n"), stats);
      sleepUntil(begin + 200);
      assertEquals(503, get(server, TILE).statusCode());
      assertTrue(stats(server).contains("data_tiles_refused 1\n"));
      sleepUntil(begin + 1200);
      assertEquals(200, get(server, TILE).statusCode());
    }
  }

  private static void sleepUntil(long epochMillis) throws InterruptedException {
    Thread.sleep(Math.max(0, epochMillis - System.currentTimeMillis()));
  }

  @Test
  void aReplacedFileIsServedInsteadOfTheSavedOne(@TempDir Path dir) throws Exception {
    byte[] other = {1, 2, 3};
    new SavedLog(dir.resolve("sycamore2027h1"))
        .write(TileClient.dataTilePath(FROM, 256), new Body(other, false, other));
    try (FixtureServer server = FixtureServer.start(PipelineFixtures.ROOT, dir, 0, Faults.NONE)) {
      assertArrayEquals(other, get(server, TILE).body());
      assertTrue(get(server, NEXT).body().length > 100_000);
    }
  }

  @Test
  void impossibleFaultsAreRefused() {
    Duration zero = Duration.ZERO;
    for (double rate : new double[] {-0.1, 1.1, Double.NaN}) {
      assertThrows(IllegalArgumentException.class, () -> new Faults(rate, zero, zero, zero, 1));
    }
    assertThrows(
        IllegalArgumentException.class, () -> new Faults(0, Duration.ofSeconds(-1), zero, zero, 1));
  }
}
