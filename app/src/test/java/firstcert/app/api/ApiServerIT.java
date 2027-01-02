package firstcert.app.api;

import static firstcert.app.pipeline.PipelineFixtures.FROM;
import static firstcert.app.pipeline.PipelineFixtures.INDEX;
import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static firstcert.app.pipeline.PipelineFixtures.SCORER;
import static firstcert.app.pipeline.PipelineFixtures.TILE_FILES;
import static firstcert.app.pipeline.PipelineFixtures.TO;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import firstcert.app.config.Config;
import firstcert.app.db.Db;
import firstcert.app.eval.DomainRanking.Place;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.TestDb;
import firstcert.app.pipeline.UnitRunner;
import firstcert.core.match.BrandIndex;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The server over real HTTP, reading a real PostgreSQL that holds a replay of the fixtures. */
class ApiServerIT {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  @TempDir static @Nullable Path tempDir;

  private static Path dir() {
    return Objects.requireNonNull(tempDir);
  }

  private static ApiServer server;
  private static long job;
  private static String day;

  @BeforeAll
  static void start() throws IOException {
    Path web = dir().resolve("web");
    Files.createDirectories(web.resolve("assets"));
    Files.writeString(web.resolve("index.html"), "<div id=\"root\"></div>");
    Files.writeString(web.resolve("assets/app-1a2b.js"), "console.log(1)");
    Files.writeString(web.resolve("favicon.svg"), "<svg/>");
    Files.writeString(dir().resolve("secret.txt"), "outside");
    Files.createSymbolicLink(web.resolve("link.txt"), dir().resolve("secret.txt"));

    job = replay();
    day =
        TestDb.query(
                "SELECT ct_day FROM alerts WHERE job_id = ? GROUP BY ct_day"
                    + " ORDER BY count(*) DESC, ct_day LIMIT 1",
                job)
            .getFirst();
    server = serve(TestDb.DB, () -> Optional.of(INDEX));
  }

  @AfterAll
  static void stop() {
    server.stop();
  }

  private static long replay() {
    long id = TestDb.newJob();
    new UnitRunner(PipelineFixtures.pipeline(8, 4), TestDb.LEASES)
        .run(TILE_FILES, LOG, TestDb.unit(id, FROM, TO));
    return id;
  }

  private static ApiServer serve(Db db, Supplier<Optional<BrandIndex>> index) {
    return serve(db, dir().resolve("web"), dir().resolve("results"), index);
  }

  static ApiServer serve(Db db, Path web, Path results, Supplier<Optional<BrandIndex>> index) {
    return serve(db, web, results, "127.0.0.0/8", index); // tests ask more often than a client may
  }

  private static ApiServer serve(
      Db db, Path web, Path results, String allowlist, Supplier<Optional<BrandIndex>> index) {
    Config c = Config.fromEnv(Map.of());
    // Port 0 picks a free port; the environment cannot ask for that.
    Config anyPort =
        new Config(
            c.env(),
            c.dbUrl(),
            c.dbUser(),
            c.dbPassword(),
            0,
            null,
            c.workerId(),
            c.leaseSeconds(),
            c.heartbeatSeconds(),
            c.maxFetchPerLog(),
            c.maxUnits(),
            c.heapLogSeconds(),
            c.scope(),
            c.indexDir(),
            web.toString(),
            results.toString(),
            allowlist,
            c.gitSha());
    return ApiServer.start(anyPort, db, index);
  }

  @Test
  void healthAndReadiness() throws Exception {
    HttpResponse<String> health = get("/healthz");
    assertEquals(200, health.statusCode());
    assertEquals("{\"status\":\"up\"}", health.body());

    HttpResponse<String> ready = get("/readyz");
    assertEquals(200, ready.statusCode());
    String sha = HexFormat.of().formatHex(INDEX.watchlist().sha256());
    assertEquals("{\"index_loaded\":true,\"db\":true,\"watchlist\":\"" + sha + "\"}", ready.body());
    assertHeader(ready, "cache-control", "no-store");
    assertHeader(ready, "x-content-type-options", "nosniff");
  }

  @Test
  void readinessShowsWhatIsMissing() throws Exception {
    Db closed = TestDb.openSeparate();
    closed.close();
    ApiServer broken = serve(closed, Optional::empty);
    try {
      HttpResponse<String> ready = get(broken, "/readyz");
      assertEquals(503, ready.statusCode());
      assertEquals("{\"index_loaded\":false,\"db\":false,\"watchlist\":null}", ready.body());
      assertEquals(200, get(broken, "/healthz").statusCode());

      HttpResponse<String> alerts = get(broken, "/api/alerts?day=" + day);
      assertEquals(503, alerts.statusCode());
      assertHeader(alerts, "retry-after", "5");
      assertHeader(alerts, "cache-control", "no-store");
    } finally {
      broken.stop();
    }
  }

  @Test
  void alertsAreThoseOfTheDayInOrderWithEveryField() throws Exception {
    HttpResponse<String> response = get("/api/alerts?day=" + day + "&limit=200");
    assertEquals(200, response.statusCode());
    assertHeader(response, "content-type", "application/json; charset=utf-8");
    assertHeader(response, "cache-control", "no-store");

    JsonNode items = MAPPER.readTree(response.body()).get("items");
    long stored =
        TestDb.number(
            "SELECT count(DISTINCT registrable) FROM alerts WHERE job_id = ? AND ct_day = ?::date",
            job,
            day);
    assertEquals(Math.min(200, stored), items.size());
    Place previous = new Place(Float.MAX_VALUE, "");
    int place = 0;
    Set<String> types = new HashSet<>();
    for (JsonNode a : items) {
      List<String> fields = new ArrayList<>();
      a.fieldNames().forEachRemaining(fields::add);
      assertEquals(
          List.of(
              "place",
              "id",
              "detector",
              "leaf_hash",
              "log",
              "entry_idx",
              "ct_time",
              "name",
              "skeleton",
              "registrable",
              "brand",
              "match_type",
              "span",
              "score"),
          fields);
      // The highest score first, then the hash of the domain.
      double score = a.get("score").asDouble();
      Place next = Place.of(a.get("registrable").asText(), score);
      assertTrue(previous.compareTo(next) < 0);
      assertTrue(score >= SCORER.config().scoreFloor());
      previous = next;
      assertEquals(++place, a.get("place").asInt());
      assertEquals("sycamore2027h1", a.get("log").asText());
      String type = a.get("match_type").asText();
      types.add(type);
      assertEquals(64, a.get("leaf_hash").asText().length());
      assertTrue(a.get("ct_time").asText().startsWith(day + "T"), a.get("ct_time").asText());
      String shown =
          a.get("skeleton").isNull() ? a.get("name").asText() : a.get("skeleton").asText();
      String span = shown.substring(a.get("span").get(0).asInt(), a.get("span").get(1).asInt());
      if (type.equals("EXACT")) {
        assertEquals(a.get("brand").asText(), span);
      } else {
        assertNotEquals(a.get("brand").asText(), span);
      }
    }
    assertTrue(types.containsAll(Set.of("EXACT", "TYPO")), types.toString());
  }

  @Test
  void theLimitIsFiftyUnlessGiven() throws Exception {
    assertEquals(3, items("/api/alerts?day=" + day + "&limit=3").size());
    assertTrue(items("/api/alerts?day=" + day).size() <= 50);
    assertEquals(0, items("/api/alerts?day=2000-01-01").size());
  }

  @Test
  void theSkeletonIsReturnedWhenTheNameDiffersFromIt() throws Exception {
    long id = TestDb.newJob();
    TestDb.execute(
        "INSERT INTO alerts (job_id, leaf_hash, log_id, entry_idx, ct_time, ct_day, name,"
            + " skeleton, registrable, brand_id, match_type, span_start, span_end, score) VALUES ("
            + id
            + ", '\\x01', 1, 7, '1990-05-05T12:00:00Z', '1990-05-05', 'xn--pypal-4ve.com',"
            + " 'paypal.com', 'xn--pypal-4ve.com', 0, 3, 0, 6, 0.5)");
    JsonNode a = items("/api/alerts?day=1990-05-05").get(0);
    assertEquals("paypal.com", a.get("skeleton").asText());
    assertEquals("APPROX", a.get("match_type").asText());
    assertEquals(0.5, a.get("score").asDouble());
  }

  @Test
  void anAlertWithoutABrandHasNoMatch() throws Exception {
    long id = TestDb.newJob();
    TestDb.execute(
        "INSERT INTO alerts (job_id, leaf_hash, log_id, entry_idx, ct_time, ct_day, name,"
            + " registrable, brand_id, score) VALUES ("
            + id
            + ", '\\x01', 1, 7, '1990-06-06T12:00:00Z', '1990-06-06', 'a.b.com', 'b.com', -1, 2.5)");
    JsonNode a = items("/api/alerts?day=1990-06-06").get(0);
    assertEquals("a.b.com", a.get("name").asText());
    for (String field : List.of("brand", "match_type", "span")) {
      assertTrue(a.has(field) && a.get(field).isNull(), field);
    }
    assertEquals(2.5, a.get("score").asDouble());
  }

  @Test
  void theNewestJobThatHasAlertsOfTheDayAnswersAfterTenSecondsAtMost() throws Exception {
    String path = "/api/alerts?day=" + day + "&limit=1";
    TestDb.newJob(); // newer, without alerts
    long first = items(path).get(0).get("id").asLong();
    assertEquals(job, jobOf(first));

    long newer = replay();
    // Nobody waits for the answers that are kept: a server without any.
    ApiServer fresh = serve(TestDb.DB, () -> Optional.of(INDEX));
    try {
      long id = MAPPER.readTree(get(fresh, path).body()).get("items").get(0).get("id").asLong();
      assertEquals(newer, jobOf(id));
      assertEquals(200, get(fresh, "/api/alerts/" + id).statusCode());
    } finally {
      fresh.stop();
    }
  }

  private static long jobOf(long alert) {
    return TestDb.number("SELECT job_id FROM alerts WHERE alert_id = ?", alert);
  }

  /** 41 at once: the burst is 40. Neither the health check nor an allowed client is limited. */
  @Test
  void tooManyRequestsAreRefusedWithEveryHeaderButNotTheHealthCheck() throws Exception {
    ApiServer limited = serve(TestDb.DB, dir(), dir(), "", () -> Optional.of(INDEX));
    try {
      List<HttpResponse<String>> refused = new ArrayList<>();
      for (int i = 0; i < 200 && refused.isEmpty(); i++) {
        HttpRequest spoofed =
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + limited.port() + "/api/none"))
                .header("X-Forwarded-For", "192.0.2." + i)
                .build();
        HttpResponse<String> r = HTTP.send(spoofed, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() == 429) {
          refused.add(r);
          assertTrue(i >= 40, "refused after " + i);
        }
      }
      assertEquals(1, refused.size(), "another X-Forwarded-For must not make another client");
      assertHeader(refused.getFirst(), "retry-after", "1");
      assertSecurityHeaders(refused.getFirst());
      for (int i = 0; i < 100; i++) {
        assertEquals(200, get(limited, "/healthz").statusCode());
      }
      assertEquals(200, get(limited, "/api/cluster").statusCode(), "counted apart");
    } finally {
      limited.stop();
    }
    for (int i = 0; i < 100; i++) {
      assertEquals(404, get("/api/none").statusCode());
    }
  }

  @Test
  void everyAnswerHasTheSecurityHeaders() throws Exception {
    for (String path :
        List.of(
            "/",
            "/alerts",
            "/assets/app-1a2b.js",
            "/favicon.svg",
            "/healthz",
            "/readyz",
            "/none.js",
            "/api/none",
            "/api/alerts",
            "/api/alerts/1",
            "/api/alerts?day=" + day,
            "/api/stats",
            "/api/cluster",
            "/api/results/none",
            "/charts/none.svg")) {
      assertSecurityHeaders(get(path));
    }
  }

  private static void assertSecurityHeaders(HttpResponse<String> r) {
    assertHeader(r, "x-content-type-options", "nosniff");
    assertHeader(r, "referrer-policy", "no-referrer");
    assertHeader(
        r,
        "content-security-policy",
        "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; object-src 'none';"
            + " form-action 'none'");
    assertTrue(r.headers().firstValue("access-control-allow-origin").isEmpty());
  }

  @Test
  void badParametersNameTheField() throws Exception {
    for (String[] bad :
        new String[][] {
          {"", "day"},
          {"?limit=3", "day"},
          {"?day=bad", "day"},
          {"?day=2026-02-30", "day"},
          {"?day=0000-01-01", "day"},
          {"?day=%2B12026-01-01", "day"},
          {"?day=2026-01-01&day=2026-01-02", "day"},
          {"?day=2026-01-01&limit=0", "limit"},
          {"?day=2026-01-01&limit=201", "limit"},
          {"?day=2026-01-01&limit=-1", "limit"},
          {"?day=2026-01-01&limit=ten", "limit"},
          {"?day=2026-01-01&limit=", "limit"},
          {"?day=2026-01-01&limt=3", "limt"}
        }) {
      HttpResponse<String> response = get("/api/alerts" + bad[0]);
      assertEquals(400, response.statusCode(), bad[0]);
      assertEquals(
          "{\"error\":\"bad_parameter\",\"field\":\"" + bad[1] + "\"}", response.body(), bad[0]);
    }
  }

  @Test
  void otherMethodsAreRefused() throws Exception {
    for (String method : List.of("POST", "PUT", "DELETE", "HEAD")) {
      HttpResponse<String> response = send(server, method, "/api/alerts?day=" + day);
      assertEquals(405, response.statusCode(), method);
      assertHeader(response, "allow", "GET");
    }
    assertEquals(405, send(server, "POST", "/").statusCode());
    assertEquals(405, send(server, "POST", "/healthz").statusCode());
  }

  @Test
  void apiPathsNeverFallBackToTheWebApp() throws Exception {
    for (String path : List.of("/api", "/api/", "/api/nope", "/api/alerts/x", "/%61pi/nope")) {
      HttpResponse<String> response = get(path);
      assertEquals(404, response.statusCode(), path);
      assertFalse(response.body().contains("root"), path);
      assertHeader(response, "cache-control", "no-store");
    }
  }

  @Test
  void clientRoutesGetIndexHtml() throws Exception {
    for (String path : List.of("/", "/alerts", "/alerts?day=2026-01-01", "/healthzz", "/assets")) {
      HttpResponse<String> response = get(path);
      assertEquals(200, response.statusCode(), path);
      assertEquals("<div id=\"root\"></div>", response.body(), path);
      assertHeader(response, "content-type", "text/html; charset=utf-8");
      assertHeader(response, "cache-control", "no-cache");
      assertHeader(response, "x-content-type-options", "nosniff");
    }
    assertEquals(404, get("/missing.js").statusCode());
    assertEquals(404, get("/assets/missing.js").statusCode());
  }

  @Test
  void assetsAreCachedForeverAlsoForHead() throws Exception {
    for (String method : List.of("GET", "HEAD")) {
      HttpResponse<String> response = send(server, method, "/assets/app-1a2b.js");
      assertEquals(200, response.statusCode());
      assertHeader(response, "cache-control", "public, max-age=31536000, immutable");
      assertHeader(response, "content-type", "text/javascript; charset=utf-8");
      assertHeader(response, "content-length", "14");
      assertEquals(method.equals("GET") ? "console.log(1)" : "", response.body());
    }
    assertHeader(get("/favicon.svg"), "cache-control", "no-cache");
  }

  @Test
  void nothingOutsideTheWebDirectoryIsServed() throws Exception {
    // Sent as written; an HTTP client might tidy the path up first.
    for (String path :
        List.of(
            "/../secret.txt",
            "/%2e%2e/secret.txt",
            "/assets/..%2f..%2fsecret.txt",
            "/..%2fsecret",
            "/%2fetc/passwd",
            "/link.txt",
            "/a%00b")) {
      String response = raw(path);
      assertTrue(response.startsWith("HTTP/1.1 404"), path + " -> " + response);
      assertFalse(response.contains("outside"), path);
      assertFalse(response.contains("root:"), path);
    }
  }

  private static String raw(String path) throws IOException {
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
      socket
          .getOutputStream()
          .write(
              ("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                  .getBytes(UTF_8));
      return new String(socket.getInputStream().readAllBytes(), UTF_8);
    }
  }

  private static JsonNode items(String path) throws Exception {
    HttpResponse<String> response = get(path);
    assertEquals(200, response.statusCode(), response.body());
    return MAPPER.readTree(response.body()).get("items");
  }

  private static HttpResponse<String> get(String path) throws Exception {
    return send(server, "GET", path);
  }

  static HttpResponse<String> get(ApiServer at, String path) throws Exception {
    return send(at, "GET", path);
  }

  private static HttpResponse<String> send(ApiServer at, String method, String path)
      throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + at.port() + path))
            .method(method, HttpRequest.BodyPublishers.noBody())
            .build();
    return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static void assertHeader(HttpResponse<?> response, String name, String value) {
    assertEquals(Optional.of(value), response.headers().firstValue(name), name);
  }
}
