package firstcert.app.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import firstcert.app.coord.Lease;
import firstcert.app.eval.DomainRanking;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.TestDb;
import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.normalize.Normalizer;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The ranking of a day over HTTP, against the ranking of the evaluation, with a real database. */
class AlertsHandlerIT {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String DAY = "1991-03-04";
  private static final long NOON = Instant.parse(DAY + "T12:00:00Z").toEpochMilli();
  private static final int ENTRIES = 64 * 256;

  private static ApiServer server;
  private static List<AlertCandidate> alerts = List.of();
  private static long job;

  @BeforeAll
  static void start(@TempDir Path dir) {
    // Few scores, so that many domains are equal, and several alerts a domain.
    Random random = new Random(20270102);
    List<MatchType> types = List.of(MatchType.EXACT, MatchType.TYPO, MatchType.APPROX);
    List<AlertCandidate> made = new ArrayList<>();
    for (int i = 0; i < 4_000; i++) {
      int n = random.nextInt(1_500);
      String domain = n % 3 == 0 ? "d" + n + ".pages.dev" : "d" + n + ".com";
      int type = random.nextInt(4);
      Match match = type == 3 ? null : new Match(random.nextInt(3), 0, 0, 1, types.get(type), type);
      made.add(alert(0, i, "n" + random.nextInt(9) + "." + domain, domain, match, 3 + n % 7));
    }
    for (int i = 0; i < 2_600; i++) {
      made.add(alert(1, 5_000 + i, "pc" + i + ".com", "pc" + i + ".com", null, 100 + i % 5));
    }
    alerts = List.copyOf(made);
    job = store(alerts);
    server = ApiServerIT.serve(TestDb.DB, dir, dir, () -> Optional.of(PipelineFixtures.INDEX));
  }

  @AfterAll
  static void stop() {
    server.stop();
  }

  private static AlertCandidate alert(
      int detector, int entry, String name, String domain, @Nullable Match match, int score) {
    byte[] leaf = {(byte) (entry >> 8), (byte) entry};
    return new AlertCandidate(
        (short) detector, "log", entry, leaf, NOON, name, name, domain, match, score);
  }

  private static long store(List<AlertCandidate> alerts) {
    long id = TestDb.newJob();
    Lease unit = TestDb.unit(id, 0, 64);
    TestDb.LEASES.commit(unit, 0, ENTRIES, ENTRIES, alerts, List.of(), List.of());
    return id;
  }

  private static JsonNode get(String path) throws Exception {
    HttpResponse<String> r = ApiServerIT.get(server, path);
    assertEquals(200, r.statusCode(), path + ": " + r.body());
    return MAPPER.readTree(r.body());
  }

  /** All pages of a request, each item as its place and domain. */
  private static List<JsonNode> pages(String query, int limit) throws Exception {
    List<JsonNode> items = new ArrayList<>();
    String cursor = "";
    int pages = 0;
    do {
      JsonNode page = get("/api/alerts?day=" + DAY + query + "&limit=" + limit + cursor);
      assertTrue(page.get("items").size() <= limit);
      page.get("items").forEach(items::add);
      assertTrue(page.has("next_cursor"));
      cursor =
          page.get("next_cursor").isNull() ? "" : "&cursor=" + page.get("next_cursor").asText();
      assertTrue(pages++ < 300, "the pages do not end");
    } while (!cursor.isEmpty());
    return items;
  }

  private static List<String> domains(List<JsonNode> items) {
    return items.stream().map(i -> i.get("registrable").asText()).toList();
  }

  private static List<String> evaluated(int detector, boolean own, int k) {
    return DomainRanking.rank(alerts.stream().filter(a -> a.detector() == detector).toList())
        .stream()
        .map(AlertCandidate::registrable)
        .filter(d -> !own || !Normalizer.isPrivateSuffix(d))
        .limit(k)
        .toList();
  }

  @Test
  void thePagesGiveEachOfTheFirstKDomainsOnceInTheOrderOfTheEvaluation() throws Exception {
    for (int[] c : new int[][] {{0, 500, 50}, {0, 2_000, 200}, {0, 7, 3}, {1, 2_000, 199}}) {
      for (boolean own : List.of(false, true)) {
        String query =
            "&detector=" + (c[0] == 0 ? "firstcert" : "pc") + "&k=" + c[1] + "&own=" + own;
        List<JsonNode> items = pages(query, c[2]);
        assertEquals(evaluated(c[0], own, c[1]), domains(items), query);
        for (int i = 0; i < items.size(); i++) {
          assertEquals(i + 1, items.get(i).get("place").asInt());
        }
      }
    }
    assertEquals(500, pages("", 200).size(), "500 without k");
    assertEquals(2_000, pages("&detector=pc&k=2000", 200).size());
  }

  @Test
  void brandAndTypeChooseAmongThePlacesAndChangeNone() throws Exception {
    List<JsonNode> all = pages("&k=800", 200);
    Set<String> types = new HashSet<>();
    for (String type : List.of("exact", "typo", "approx", "none")) {
      List<JsonNode> expected =
          all.stream()
              .filter(i ->
                  type.equals(
                      i.get("match_type")
                          .asText("none")
                          .replace("null", "none")
                          .toLowerCase(Locale.ROOT)))
              .toList();
      assertTrue(!expected.isEmpty(), type);
      assertEquals(expected, pages("&k=800&match_type=" + type, 7), type);
      types.add(type);
    }
    assertEquals(4, types.size());
    String brand = PipelineFixtures.INDEX.watchlist().brands().get(1).label();
    List<JsonNode> expected =
        all.stream().filter(i -> brand.equals(i.get("brand").asText())).toList();
    assertTrue(!expected.isEmpty());
    assertEquals(expected, pages("&k=800&brand=" + brand, 7));
    assertEquals(0, pages("&brand=no-such-brand", 7).size());
  }

  /** Also when a newer job answers new requests in the meantime. */
  @Test
  void aCursorStaysInItsJob() throws Exception {
    String day = "1991-03-05";
    String later = "UPDATE alerts SET ct_day = '" + day + "' WHERE job_id = ";
    List<AlertCandidate> some = alerts.subList(0, 300);
    long older = store(some);
    TestDb.execute(later + older);
    String path = "/api/alerts?day=" + day + "&limit=10";
    JsonNode first = get(path);
    String cursor = first.get("next_cursor").asText();

    long newer = store(List.of(alert(0, 1, "only.com", "only.com", null, 9)));
    TestDb.execute(later + newer);
    List<String> expected =
        DomainRanking.rank(some).stream().map(AlertCandidate::registrable).limit(20).toList();
    List<String> seen = new ArrayList<>(domains(list(first)));
    seen.addAll(domains(list(get(path + "&cursor=" + cursor))));
    assertEquals(expected, seen);
  }

  private static List<JsonNode> list(JsonNode page) {
    List<JsonNode> items = new ArrayList<>();
    page.get("items").forEach(items::add);
    return items;
  }

  @Test
  void oneAlertByItsId() throws Exception {
    JsonNode item = get("/api/alerts?day=" + DAY + "&limit=1").get("items").get(0);
    JsonNode one = get("/api/alerts/" + item.get("id").asLong());
    assertEquals(item.get("registrable"), one.get("registrable"));
    assertEquals("firstcert", one.get("detector").asText());
    for (String path :
        List.of("/0", "/999999999999999999", "/", "/-1", "/x", "/9999999999999999999", "/1/2")) {
      assertEquals(404, ApiServerIT.get(server, "/api/alerts" + path).statusCode(), path);
    }
    assertEquals(400, ApiServerIT.get(server, "/api/alerts/1?x=1").statusCode());
  }

  @Test
  void badParametersNameTheField() throws Exception {
    String tooShort = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[43]);
    String longText = "a".repeat(257);
    for (String[] bad :
        new String[][] {
          {"k=0", "k"},
          {"k=2001", "k"},
          {"k=1e3", "k"},
          {"detector=null", "detector"},
          {"detector=0", "detector"},
          {"own=1", "own"},
          {"brand=", "brand"},
          {"brand=" + "a".repeat(65), "brand"},
          {"brand=" + longText, "brand"},
          {"match_type=EXACT", "match_type"},
          {"cursor=", "cursor"},
          {"cursor=***", "cursor"},
          {"cursor=" + tooShort, "cursor"},
          {"cursor=" + longText, "cursor"},
          {longText + "=1", "query"},
          {"limit=3&limit=3", "limit"},
          {"offset=3", "offset"}
        }) {
      HttpResponse<String> r = ApiServerIT.get(server, "/api/alerts?day=" + DAY + "&" + bad[0]);
      assertEquals(400, r.statusCode(), bad[0]);
      assertEquals(bad[1], MAPPER.readTree(r.body()).get("field").asText(), bad[0]);
    }
  }

  @Test
  void theStatisticsCountRowsAndDomainsBeforeAndAfterTheCut() throws Exception {
    JsonNode stats = get("/api/stats?from=" + DAY + "&to=" + DAY);
    assertEquals(2_000, stats.get("k").asInt());
    assertEquals(2, stats.get("items").size());
    JsonNode firstcert = stats.get("items").get(0);
    assertEquals(DAY, firstcert.get("day").asText());
    assertEquals("firstcert", firstcert.get("detector").asText());
    assertEquals(job, firstcert.get("job").asLong());
    long domains = evaluated(0, false, 9_999).size();
    assertEquals(domains, firstcert.get("domains").asLong());
    assertEquals(domains, firstcert.get("domains_after_cut").asLong());
    assertNotEquals(domains, firstcert.get("rows").asLong());
    JsonNode pc = stats.get("items").get(1);
    assertEquals(2_600, pc.get("rows").asLong());
    assertEquals(2_000, pc.get("domains_after_cut").asLong());

    assertEquals(200, ApiServerIT.get(server, "/api/stats").statusCode());
    assertEquals(0, get("/api/stats?from=1991-04-01&to=1991-05-01").get("items").size());
    for (String bad :
        List.of(
            "from=1991-04-01&to=1991-05-02", "from=1991-04-02&to=1991-04-01", "from=x", "day=1")) {
      assertEquals(400, ApiServerIT.get(server, "/api/stats?" + bad).statusCode(), bad);
    }
  }
}
