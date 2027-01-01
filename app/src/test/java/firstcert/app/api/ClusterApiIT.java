package firstcert.app.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import firstcert.app.coord.JobPlanner;
import firstcert.app.coord.Lease;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.TestDb;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The cluster and results API over real HTTP and a real PostgreSQL. */
class ClusterApiIT {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newHttpClient();
  private static final int UNIT = JobPlanner.UNIT_ENTRIES;
  private static final String HOST_A = "ip-10-0-0-7.ec2.internal";
  private static final String HOST_B = "3f2a9c1d77be";

  private Path dir;
  private short log;
  private ApiServer server;

  @BeforeEach
  void start(@TempDir Path temp) {
    dir = temp;
    log = TestDb.STORE.logId(PipelineFixtures.LOG);
    server = serve(TestDb.DB);
  }

  @AfterEach
  void stop() {
    server.stop();
  }

  private ApiServer serve(Db db) {
    return ApiServerIT.serve(db, dir.resolve("web"), dir.resolve("results"), Optional::empty);
  }

  private long job(int units) {
    return JobPlanner.createReplayJob(
        TestDb.DB, TestDb.PROVENANCE, List.of(new LogRange(log, 0, (long) units * UNIT)));
  }

  private static Lease claim(long job, String worker) {
    return TestDb.LEASES.claim(job, worker).orElseThrow();
  }

  private static void commit(Lease l, long from, long to) {
    TestDb.LEASES.commit(l, from, to, to - from, List.of(), List.of(), List.of());
  }

  private static void expire(Lease l) {
    TestDb.execute(
        "UPDATE work_units SET lease_expires_at = now() - interval '1 s', updated_at = now() -"
            + " interval '11 s' WHERE unit_id = "
            + l.unitId());
  }

  @Test
  void unitsWorkersAndCountersComeFromTheDatabaseWithoutHostNames() throws Exception {
    long job = job(5);
    Lease done = claim(job, HOST_A);
    commit(done, 0, UNIT);
    Lease lost = claim(job, HOST_A);
    expire(lost);
    Lease taken = claim(job, HOST_B);
    assertEquals(lost.unitId(), taken.unitId());
    Lease dead = claim(job, HOST_A);
    expire(dead);
    TestDb.execute(
        "UPDATE work_units SET state = 'inconsistent' WHERE unit_id = " + (dead.unitId() + 1));

    HttpResponse<String> response = get("/api/cluster");
    assertEquals(200, response.statusCode());
    assertEquals(Optional.of("no-store"), response.headers().firstValue("cache-control"));
    assertFalse(response.body().contains(HOST_A), response.body());
    assertFalse(response.body().contains(HOST_B), response.body());
    JsonNode body = MAPPER.readTree(response.body());
    assertEquals(job, body.at("/job/id").asLong());
    assertTrue(body.at("/job/finished_at").isNull());
    List<String> units = new ArrayList<>();
    for (JsonNode u : body.get("units")) {
      assertEquals(
          List.of("id", "log", "start", "end", "done_upto", "owner", "epoch", "state"), fields(u));
      units.add(u.get("state").asText() + " " + u.get("owner").asText() + " " + u.get("epoch"));
    }
    assertEquals(
        List.of(
            "done worker 1 1",
            "leased worker 2 2",
            "expired worker 1 1",
            "inconsistent null 0",
            "pending null 0"),
        units);
    JsonNode first = body.at("/workers/0");
    assertEquals(
        List.of(
            "id",
            "entries_per_s",
            "units_held",
            "units_expired",
            "last_heartbeat",
            "heartbeat_age_s"),
        fields(first));
    assertEquals("worker 1", first.get("id").asText());
    assertEquals(0, first.get("units_held").asInt());
    assertEquals(1, first.get("units_expired").asInt());
    assertEquals(1, body.at("/workers/1/units_held").asInt());
    assertEquals(1, body.at("/counters/units_taken_over").asInt());
    assertEquals(0, body.at("/counters/rejected").asInt());
    assertEquals(List.of("units_taken_over", "rejected"), fields(body.get("counters")));
    assertTrue(body.get("audit").isNull());
  }

  @Test
  void manyTabsShareOneReadingAndTheSpeedStaysRight() throws Exception {
    long job = job(2);
    Lease a = claim(job, HOST_A);
    String path = "/api/cluster?job=" + job;
    JsonNode before = MAPPER.readTree(get(path).body());
    assertTrue(before.at("/workers/0/entries_per_s").isNull(), "one reading gives no speed");

    commit(a, 0, 8192);
    Thread.sleep(950); // a little early, as a page may be
    List<CompletableFuture<HttpResponse<String>>> tabs = new ArrayList<>();
    for (int i = 0; i < 50; i++) {
      tabs.add(HTTP.sendAsync(request(path), HttpResponse.BodyHandlers.ofString()));
    }
    Set<String> bodies = new HashSet<>();
    for (CompletableFuture<HttpResponse<String>> t : tabs) {
      bodies.add(t.join().body());
    }
    assertEquals(1, bodies.size());
    JsonNode after = MAPPER.readTree(bodies.iterator().next());
    double seconds =
        Duration.between(
                    Instant.parse(before.get("taken_at").asText()),
                    Instant.parse(after.get("taken_at").asText()))
                .toMillis()
            / 1000.0;
    assertTrue(seconds >= 0.99, "read again after " + seconds + " s");
    assertEquals(8192 / seconds, after.at("/workers/0/entries_per_s").asDouble(), 1);
  }

  @Test
  void theAuditIsThatOfTheDatabaseAndADigestNeedsAKillTestOfThisVeryJob() throws Exception {
    long job = job(2);
    for (int i = 0; i < 2; i++) {
      Lease l = claim(job, HOST_A);
      commit(l, l.startIdx(), l.endIdx());
    }
    assertTrue(TestDb.STORE.finishJob(job));
    assertTrue(MAPPER.readTree(get("/api/cluster?job=" + job).body()).get("audit").isNull());
    TestDb.execute(
        "UPDATE unit_audits SET root_ok = true WHERE unit_id IN"
            + " (SELECT unit_id FROM work_units WHERE job_id = "
            + job
            + ")");

    assertEquals(
        List.of("2", "2", "2", "0", "null"), audit(killTest(job, 2 * UNIT, "20000101T000000Z")));
    assertEquals("null", audit(killTest(job, UNIT, "29990101T000000Z")).getLast());
    assertEquals("null", audit(killTest(job + 1, 2 * UNIT, "29990101T000000Z")).getLast());
    assertEquals("true", audit(killTest(job, 2 * UNIT, "29990101T000000Z")).getLast());

    TestDb.execute(
        "UPDATE unit_audits SET processed = processed - 1, root_ok = false WHERE unit_id ="
            + " (SELECT min(unit_id) FROM work_units WHERE job_id = "
            + job
            + ")");
    assertEquals(
        List.of("2", "2", "1", "1", "true"), audit(killTest(job, 2 * UNIT, "29990101T000000Z")));
  }

  private record KillTest(long job, String json) {}

  private static KillTest killTest(long job, long to, String time) {
    String run =
        "{\"run_id\":\"%s-abcdef\",\"env\":\"local\",\"kind\":\"node_kill\",\"job_id\":%d,"
                .formatted(time, job)
            + "\"range\":[{\"log\":\"%s\",\"from\":0,\"to\":%d}],\"digest_match\":true}"
                .formatted(PipelineFixtures.LOG.name(), to);
    return new KillTest(job, "{\"runs\":[" + run + "]}");
  }

  /** What a server that publishes this kill test says about the audit. */
  private List<String> audit(KillTest test) throws Exception {
    long job = TestDb.number("SELECT max(job_id) FROM jobs");
    Files.createDirectories(dir.resolve("results"));
    Files.writeString(dir.resolve("results/failure.json"), test.json());
    ApiServer s = serve(TestDb.DB);
    try {
      JsonNode body = MAPPER.readTree(send(s, "/api/cluster?job=" + job).body());
      JsonNode a = body.get("audit");
      assertEquals(job, body.get("last_audited_job").asLong());
      return List.of(
          a.get("units").asText(),
          a.get("units_audited").asText(),
          a.get("units_root_ok").asText(),
          a.get("gaps").asText(),
          a.get("digest_match").asText());
    } finally {
      s.stop();
    }
  }

  @Test
  void badRequestsAndAnOutageOfTheDatabase() throws Exception {
    assertEquals(404, get("/api/cluster?job=999999999").statusCode());
    for (String bad : List.of("?job=", "?job=x", "?job=-1", "?jobs=1", "?job=1&job=2")) {
      HttpResponse<String> r = get("/api/cluster" + bad);
      assertEquals(400, r.statusCode(), bad);
      assertEquals("{\"error\":\"bad_parameter\",\"field\":\"job\"}", r.body());
    }
    for (int i = 1; i < 4; i++) {
      assertEquals(404, get("/api/cluster?job=" + (999999999 + i)).statusCode());
    }
    HttpResponse<String> tooMany = get("/api/cluster?job=999999990");
    assertEquals(503, tooMany.statusCode());
    assertEquals("{\"error\":\"too_many_jobs\"}", tooMany.body());
    assertEquals(200, get("/api/cluster").statusCode(), "the newest job is always there");

    Db closed = TestDb.openSeparate();
    closed.close();
    ApiServer broken = serve(closed);
    try {
      HttpResponse<String> r = send(broken, "/api/cluster");
      assertEquals(503, r.statusCode());
      assertEquals("{\"error\":\"database_unavailable\"}", r.body());
      assertEquals(Optional.of("1"), r.headers().firstValue("retry-after"));
    } finally {
      broken.stop();
    }
  }

  @Test
  void theAnswerIsCompressedOnRequest() throws Exception {
    long job = job(1);
    HttpRequest request =
        HttpRequest.newBuilder(uri(server, "/api/cluster?job=" + job))
            .header("Accept-Encoding", "gzip, br")
            .build();
    HttpResponse<byte[]> r = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(Optional.of("gzip"), r.headers().firstValue("content-encoding"));
    try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(r.body()))) {
      String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      assertEquals(job, MAPPER.readTree(json).at("/job/id").asLong());
    }
  }

  @Test
  void onlyPublishedResultsAndChartsAreServed() throws Exception {
    Path results = dir.resolve("results");
    Files.createDirectories(results.resolve("charts"));
    Files.createDirectories(results.resolve("raw"));
    Files.writeString(results.resolve("jmh.json"), "{\"rows\":[]}");
    Files.writeString(results.resolve("other.json"), "{}");
    Files.writeString(results.resolve("raw/jmh.json"), "{}");
    Files.writeString(results.resolve("charts/scaling.svg"), "<svg/>");

    HttpResponse<String> jmh = get("/api/results/jmh");
    assertEquals(200, jmh.statusCode());
    assertEquals("{\"rows\":[]}", jmh.body());
    for (String path :
        List.of(
            "/api/results/headline",
            "/api/results/other",
            "/api/results/raw/jmh",
            "/api/results/..%2fresults%2fjmh",
            "/api/results/",
            "/charts/",
            "/charts/none",
            "/charts/..%2fjmh.json")) {
      HttpResponse<String> r = get(path);
      assertEquals(404, r.statusCode(), path);
      assertEquals("{\"error\":\"not_found\"}", r.body(), path);
    }
    HttpResponse<String> chart = get("/charts/scaling.svg");
    assertEquals(200, chart.statusCode());
    assertEquals(Optional.of("image/svg+xml"), chart.headers().firstValue("content-type"));
  }

  private static List<String> fields(JsonNode node) {
    List<String> names = new ArrayList<>();
    node.fieldNames().forEachRemaining(names::add);
    return names;
  }

  private HttpResponse<String> get(String path) throws Exception {
    return send(server, path);
  }

  private static HttpResponse<String> send(ApiServer s, String path) throws Exception {
    return HTTP.send(
        HttpRequest.newBuilder(uri(s, path)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpRequest request(String path) {
    return HttpRequest.newBuilder(uri(server, path)).build();
  }

  private static URI uri(ApiServer s, String path) {
    return URI.create("http://127.0.0.1:" + s.port() + path);
  }
}
