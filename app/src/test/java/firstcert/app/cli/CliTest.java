package firstcert.app.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import firstcert.app.config.Config;
import firstcert.app.eval.SliceEntry;
import firstcert.app.eval.SliceFetcher;
import firstcert.app.eval.SliceFile;
import firstcert.core.score.ScorerConfig;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliTest {
  private static final String SCORER = "../config/scorer-v1.json";

  @Test
  void argsParsesValuesAndSwitches() {
    Args a = Args.parse(List.of("--once", "--log", "x", "--minutes", "5"), Set.of("once"));
    assertTrue(a.flag("once"));
    assertEquals("x", a.required("log"));
    assertEquals(5, a.integer("minutes", 60));
    assertEquals(60, a.integer("absent", 60));
  }

  @Test
  void argsRejectsBadShapes() {
    assertThrows(Args.UsageException.class, () -> Args.parse(List.of("x"), Set.of()));
    assertThrows(Args.UsageException.class, () -> Args.parse(List.of("--log"), Set.of()));
    assertThrows(
        Args.UsageException.class,
        () -> Args.parse(List.of("--minutes", "many"), Set.of()).integer("minutes", 1));
  }

  @Test
  void aJobCoversOneTileRangeForEachLog() {
    List<JobCommand.TileRange> ranges =
        jobRanges(
            "--log", "sycamore2027h1,parcelyard2027h1", "--from-tile", "5,70", "--to-tile", "8,71");
    assertEquals(
        List.of("sycamore2027h1 5 8", "parcelyard2027h1 70 71"),
        ranges.stream().map(r -> r.log().name() + " " + r.from() + " " + r.to()).toList());
    for (String[] bad :
        new String[][] {
          {"--log", "sycamore2027h1,parcelyard2027h1", "--from-tile", "5", "--to-tile", "8,71"},
          {"--log", "sycamore2027h1", "--from-tile", "5", "--to-tile", "5"},
          {"--log", "sycamore2027h1", "--from-tile", "-1", "--to-tile", "5"},
          {"--log", "sycamore2027h1", "--from-tile", "1"},
          {"--log", "sycamore2027h1"},
          {"--log", "sycamore2027h1,sycamore2027h1", "--from-tile", "1,1", "--to-tile", "2,2"},
          {"--log", "sycamore2027h1", "--from-tile", "1", "--to-tile", "2", "--from", "2026-12-10"}
        }) {
      assertThrows(Args.UsageException.class, () -> jobRanges(bad), String.join(" ", bad));
    }
  }

  @Test
  void theBaseUrlOfTheLogsMustEndWithASlash() {
    assertNull(Config.fromEnv(Map.of()).logBaseUrl());
    assertNull(Config.fromEnv(Map.of("FC_LOG_BASE_URL", "")).logBaseUrl());
    String url = "http://fixture-log:8081/";
    assertEquals(URI.create(url), Config.fromEnv(Map.of("FC_LOG_BASE_URL", url)).logBaseUrl());
    for (String bad : List.of("http://fixture-log:8081", "fixture-log:8081/", "file:///x/")) {
      assertThrows(
          IllegalArgumentException.class, () -> Config.fromEnv(Map.of("FC_LOG_BASE_URL", bad)));
    }
  }

  @Test
  void anIndexThatIsThereIsKept(@TempDir Path dir) throws IOException {
    List<String> args =
        List.of(
            "build",
            "--watchlist",
            "../data/watchlist/watchlist-v0.json",
            "--out",
            dir.toString(),
            "--if-missing");
    run(out -> IndexCommand.run(args, out));
    // A new build has new secret keys, so other bytes.
    byte[] built = Files.readAllBytes(dir.resolve("watchlist-v0.fcix"));
    run(out -> IndexCommand.run(args, out));
    assertArrayEquals(built, Files.readAllBytes(dir.resolve("watchlist-v0.fcix")));
  }

  private static List<JobCommand.TileRange> jobRanges(String... args) {
    List<String> all = new ArrayList<>(List.of(args));
    all.addAll(List.of("--log-list", "../data/ct/log_list.json"));
    return JobCommand.ranges(Args.parse(all, Set.of()));
  }

  @Test
  void candidatesTableListsUsableLogsAtTheDate() {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    LogsCommand.run(
        List.of("candidates", "--at", "2027-03-19", "--log-list", "../data/ct/log_list.json"),
        new PrintStream(buf, true, StandardCharsets.UTF_8));
    String out = buf.toString(StandardCharsets.UTF_8);
    assertTrue(out.startsWith("NAME"));
    assertTrue(out.contains("sycamore2027h1"));
    assertTrue(out.contains("usable at 2027-03-19T00:00:00Z"));
    assertTrue(!out.contains("monument2027h1"), "Sectigo Monument is only qualified");
  }

  @Test
  void indexBuildThenMatch(@TempDir Path dir) {
    String built =
        run(out ->
            IndexCommand.run(
                List.of(
                    "build",
                    "--watchlist",
                    "../data/watchlist/watchlist-v0.json",
                    "--out",
                    dir.toString()),
                out));
    assertTrue(built.contains("brands\t10000"), built);
    assertTrue(built.contains("distinct delete-keys\t"), built);
    assertTrue(built.contains("delete-key table capacity\t"), built);
    assertTrue(built.contains("delete-key load factor\t0.500"), built);
    assertTrue(built.contains("tranco bytes\t"), built);
    String index = dir.resolve("watchlist-v0.fcix").toString();
    assertTrue(
        match("login-paypal-secure.com", index)
            .startsWith("EXACT\tpaypal\tlogin-paypal-secure\t6-12\t"));
    assertTrue(
        match("xn--pypal-4ve.com", index).startsWith("EXACT\tpaypal\tpaypal\t0-6\td=0\tscore="));
    assertTrue(match("paypa1.com", index).contains("TYPO\tpaypal\tpaypa1\t0-6\td=1\t"));
    assertEquals("NO_MATCH\tpaypal.com\tis on the Tranco list\n", match("paypal.com", index));
    assertEquals("REJECTED\tINVALID_SYNTAX\n", match("a b.com", index));
    assertThrows(Args.UsageException.class, () -> match("--index", index));
  }

  @Test
  void replayPrintsTheAlertsOfTheFixtureTiles() {
    String out = run(o -> ReplayCommand.run(replay("--source", "fixtures", "--threads", "2"), o));
    List<String> lines = out.lines().toList();
    assertTrue(lines.size() > 100, "only " + lines.size() + " alerts");
    assertTrue(lines.stream().allMatch(l -> l.startsWith("{\"log\":\"sycamore2027h1\"")));
  }

  @Test
  void replayRefusesBadOptions() {
    for (List<String> bad :
        List.of(
            replay(),
            replay("--source", "disk"),
            replay("--source", "http"),
            replay("--source", "fixtures", "--sink", "file"),
            replay("--source", "fixtures", "--reuse"),
            replay("--source", "fixtures", "--threads", "0"),
            replay("--source", "fixtures", "--from-tile", "-1"),
            replay("--source", "fixtures", "--from-tile", "9", "--to-tile", "9"))) {
      assertThrows(Args.UsageException.class, () -> ReplayCommand.run(bad, System.out));
    }
  }

  @Test
  void sliceNeverReachesIntoTheEvaluationWindow() {
    List<String> args =
        List.of("--log", "sycamore2027h1", "--from", "2026-12-31", "--to", "2027-01-01T00:00:01Z");
    for (String sub : List.of("measure", "fetch")) {
      List<String> all = new ArrayList<>(List.of(sub));
      all.addAll(args);
      assertThrows(Args.UsageException.class, () -> SliceCommand.run(all, System.out));
    }
  }

  @Test
  void tuneWritesResultsAndOnlyOnRequestTheConfiguration(@TempDir Path dir) throws IOException {
    Path slice = dir.resolve("slice");
    Path log = slice.resolve("log1");
    List<Path> files = SliceFetcher.files(log, 0, 1);
    Files.createDirectories(log);
    Files.writeString(
        log.resolve("slice.json"),
        """
        {"log": "log1", "from": "2026-12-10T00:00:00Z", "to": "2026-12-10T06:00:00Z",
         "first_entry": 0, "end_entry": 256}
        """);
    List<String> args =
        new ArrayList<>(
            List.of("--slice", slice.toString(), "--scorer", dir + "/config/scorer-v1.json"));
    args.addAll(List.of("--watchlist", "../data/watchlist/watchlist-v0.json"));
    args.addAll(List.of("--out", dir + "/results", "--csv-out", dir + "/csv", "--threads", "1"));
    assertThrows(Args.UsageException.class, () -> TuneCommand.run(args, System.out));

    long time = Instant.parse("2026-12-10T01:00:00Z").toEpochMilli();
    try (SliceFile.Writer w =
        new SliceFile.Writer(Files.newOutputStream(files.getFirst()), "log1", 0, 1)) {
      w.write(new SliceEntry(0, time, new byte[32], List.of("paypal-login-x.com")));
      w.finish(0);
    }
    Path config = dir.resolve("config");
    Files.createDirectories(config);
    for (String name :
        List.of("scorer-v1.json", "keywords.txt", "stopwords-v2.txt", "ordinary-words-v2.txt")) {
      Files.copy(Path.of("../config", name), config.resolve(name));
    }
    Files.writeString(config.resolve("stopwords-v2.txt"), "paypal TYPO\n");
    String before = Files.readString(config.resolve("scorer-v1.json"));
    assertTrue(run(o -> TuneCommand.run(args, o)).contains("floor 0.10 (chosen)"));
    assertEquals("paypal TYPO\n", Files.readString(config.resolve("stopwords-v2.txt")));
    assertEquals(before, Files.readString(config.resolve("scorer-v1.json")));
    List<String> csv = Files.readAllLines(dir.resolve("csv/top200.csv"));
    assertTrue(csv.get(1).contains(",paypal-login-x.com,paypal,"), csv.get(1));

    args.add("--write-config");
    run(o -> TuneCommand.run(args, o));
    assertEquals("", Files.readString(config.resolve("stopwords-v2.txt")));
    ScorerConfig written = ScorerConfig.load(config.resolve("scorer-v1.json"));
    assertEquals(0.1, written.scoreFloor());
    try (Stream<Path> results = Files.list(dir.resolve("results"))) {
      JsonNode doc = new ObjectMapper().readTree(results.findFirst().orElseThrow().toFile());
      for (String field :
          List.of("env", "git_sha", "run_id", "variants", "classes", "suppressed")) {
        assertTrue(doc.has(field), field);
      }
    }
  }

  @Test
  void tailRefusesBadOptions() {
    for (String bad :
        List.of(
            "--log x",
            "--once --follow --log x",
            "--follow --sink jdbc",
            "--follow --minutes 0 --sink jdbc",
            "--follow --minutes 1",
            "--follow --minutes 1 --sink stdout")) {
      assertThrows(
          Args.UsageException.class,
          () -> TailCommand.run(List.of(bad.split(" ", -1)), System.out),
          bad);
    }
  }

  /** Tests run in the app module, so every path needs its option. */
  private static List<String> replay(String... options) {
    List<String> args = new ArrayList<>(List.of(options));
    args.addAll(List.of("--log-list", "../data/ct/log_list.json"));
    args.addAll(List.of("--watchlist", "../data/watchlist/watchlist-v0.json"));
    args.addAll(List.of("--scorer", SCORER));
    args.addAll(List.of("--fixtures-dir", "../ct/src/test/resources/tiles"));
    return args;
  }

  private static String match(String name, String index) {
    return run(out -> MatchCommand.run(List.of(name, "--index", index, "--scorer", SCORER), out));
  }

  private static String run(Consumer<PrintStream> command) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    command.accept(new PrintStream(buf, true, StandardCharsets.UTF_8));
    return buf.toString(StandardCharsets.UTF_8);
  }
}
