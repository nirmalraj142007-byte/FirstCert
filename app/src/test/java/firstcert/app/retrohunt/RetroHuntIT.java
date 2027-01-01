package firstcert.app.retrohunt;

import static firstcert.app.pipeline.PipelineFixtures.FROM;
import static firstcert.app.pipeline.PipelineFixtures.INDEX;
import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static firstcert.app.pipeline.PipelineFixtures.SCOPE;
import static firstcert.app.pipeline.PipelineFixtures.TILE_FILES;
import static firstcert.app.pipeline.PipelineFixtures.TO;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.coord.Heartbeater;
import firstcert.app.coord.JobPlanner;
import firstcert.app.coord.LeaseRepository;
import firstcert.app.coord.Worker;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore.Kind;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.app.pipeline.Pipeline;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.TestDb;
import firstcert.app.results.RunInfo;
import firstcert.core.match.BrandIndex;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.NameScorer;
import firstcert.core.score.ScoredMatch;
import firstcert.core.score.Scorer;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Ten brands are added to the 10,000 of the watchlist. Three jobs read the same tiles: the original
 * one, the retro-hunt with an index of the ten alone, and a full one with all 10,010.
 */
class RetroHuntIT {
  /** They occur in the names of the saved tiles, some next to a brand of the watchlist. */
  private static final String TEN =
      """
      10000 techteam
      10001 alternative
      10002 narsa
      10003 dashboard
      10004 leniu
      10005 madu303
      10006 senetic
      10007 promenter
      10008 utobo
      10009 sushiro
      """;

  private static AddedBrands added;
  private static BrandIndex full;

  /** One stored alert. */
  private record Row(String key, int brand, String name, String place, float score) {}

  @BeforeAll
  static void addTheBrands(@TempDir Path dir) throws IOException {
    Path json = Path.of("../data/watchlist/watchlist-v0.json");
    Watchlist base = Watchlist.load(json);
    TrancoList tranco = TrancoList.read(base.trancoFile(json));
    added = AddedBrands.load(Files.writeString(dir.resolve("added.txt"), TEN), base, tranco);
    full = BrandIndex.build(added.all(), tranco);
  }

  private static Map<String, Row> run(
      Kind kind, CertificateMatcher matcher, Watchlist w, NameScorer s) {
    short log = TestDb.STORE.logId(LOG);
    Provenance p =
        new Provenance(
            w, null, HexFormat.of().parseHex(s.sha256()), new RunInfo("run", "local", "test-sha"));
    long job =
        JobPlanner.createJob(TestDb.DB, kind, p, List.of(new LogRange(log, FROM * 256, TO * 256)));
    assertEquals(kind, TestDb.STORE.job(job).orElseThrow().kind());
    try (Db connection = TestDb.openForHeartbeats();
        Heartbeater h =
            new Heartbeater(
                new LeaseRepository(connection, Duration.ofSeconds(10)), Duration.ofSeconds(3))) {
      new Worker(new Pipeline(matcher, 8, 4, SCOPE), TestDb.STORE, TestDb.LEASES, h, "a", 2)
          .run(job, TILE_FILES, Map.of(log, LOG));
    }
    Map<String, Row> rows = new HashMap<>();
    for (String line :
        TestDb.query(
            """
            SELECT encode(leaf_hash, 'hex') || '/' || brand_id || '/' || registrable, brand_id,
              name, entry_idx || ',' || match_type || ',' || span_start || ',' || span_end, score
            FROM alerts WHERE job_id = ? AND brand_id >= 0
            """,
            job)) {
      String[] c = line.split(" ", -1);
      rows.put(c[0], new Row(c[0], Integer.parseInt(c[1]), c[2], c[3], Float.parseFloat(c[4])));
    }
    return rows;
  }

  private static Map<String, Row> original(NameScorer scorer) {
    return run(Kind.REPLAY, new CertificateMatcher(INDEX, scorer), INDEX.watchlist(), scorer);
  }

  private static Map<String, Row> retroHunt(NameScorer ofAdded) {
    return run(
        Kind.RETROHUNT,
        CertificateMatcher.ofAddedBrands(added.buildIndex(), ofAdded, added.firstId()),
        added.all(),
        ofAdded);
  }

  private static Map<String, Row> fullRun(NameScorer ofAll) {
    return run(Kind.REPLAY, new CertificateMatcher(full, ofAll), added.all(), ofAll);
  }

  private static Map<String, Row> ofAddedBrands(Map<String, Row> rows) {
    return rows.values().stream()
        .filter(r -> r.brand() >= added.firstId())
        .collect(Collectors.toMap(Row::key, r -> r));
  }

  /** V1 rates every match by itself, so the two runs together are exactly a full one. */
  @Test
  void withAScoreForEachMatchTheRetroHuntIsTheDifference() {
    Map<String, Row> original = original(new Scorer(PipelineFixtures.UNTUNED, INDEX.watchlist()));
    Map<String, Row> retro = retroHunt(new Scorer(PipelineFixtures.UNTUNED, added.added()));
    Map<String, Row> all = fullRun(new Scorer(PipelineFixtures.UNTUNED, added.all()));
    assertTrue(retro.size() >= 10, retro.toString());
    assertEquals(ofAddedBrands(all), retro);
    Map<String, Row> difference = new HashMap<>(all);
    original.forEach((key, row) -> assertEquals(row, difference.remove(key)));
    assertEquals(retro, difference);
  }

  /**
   * v3 gives a name one score, for its best brand. The retro-hunt does not know the old brands, so
   * it also has the names that a full run counts for one of these. Nothing else may differ.
   */
  @Test
  void withAScoreForEachNameOnlyNamesOfOldBrandsDiffer(@TempDir Path dir) throws IOException {
    Path config = withHigherScores(dir);
    NameScorer ofAll = NameScorer.load(config, added.all());
    Map<String, Row> retro = retroHunt(NameScorer.load(config, added.added()));
    Map<String, Row> expected = ofAddedBrands(fullRun(ofAll));
    assertTrue(expected.size() >= 10, expected.toString());

    int changed = 0;
    for (Row r : expected.values()) {
      Row found = retro.remove(r.key());
      if (found == null) {
        throw new AssertionError("the retro-hunt has missed " + r);
      }
      if (!found.equals(r)) {
        changed++;
        assertTrue(found.score() >= r.score(), r + " became " + found);
        assertCountsForAnOldBrand(found, ofAll);
      }
    }
    assertTrue(!retro.isEmpty(), "no name has an old and an added brand");
    retro.values().forEach(r -> assertCountsForAnOldBrand(r, ofAll));
    System.out.printf(
        "retro-hunt with v3: %d alerts of a full run found, %d with another name or score;"
            + " %d more%n",
        expected.size(), changed, retro.size());
  }

  private static void assertCountsForAnOldBrand(Row r, NameScorer ofAll) {
    if (!(new Normalizer().normalize(r.name()) instanceof Normalized(var name))) {
      throw new AssertionError(r);
    }
    List<ScoredMatch> rated = ofAll.rate(name, full.match(name));
    assertEquals(1, rated.size(), r.toString());
    var match = rated.getFirst().match();
    assertTrue(
        match != null && match.brandId() < added.firstId(), r + " is rated as " + rated.getFirst());
  }

  /**
   * The real model with a constant added to every score, as five tiles have hardly any phishing:
   * the names of the added brands would all get 0. Differences between scores stay as they are.
   */
  private static Path withHigherScores(Path dir) throws IOException {
    Path copy = Files.createDirectories(dir.resolve("config"));
    try (DirectoryStream<Path> files = Files.newDirectoryStream(Path.of("../config"))) {
      for (Path f : files) {
        Files.copy(f, copy.resolve(f.getFileName().toString()));
      }
    }
    Path json = copy.resolve("scorer-v3.json");
    String text = Files.readString(json);
    String higher = text.replaceFirst("\"base\": [0-9.]+", "\"base\": 20");
    assertTrue(!higher.equals(text));
    return Files.writeString(json, higher);
  }
}
