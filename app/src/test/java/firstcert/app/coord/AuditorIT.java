package firstcert.app.coord;

import static firstcert.app.pipeline.PipelineFixtures.FROM;
import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static firstcert.app.pipeline.PipelineFixtures.TILE_FILES;
import static firstcert.app.pipeline.PipelineFixtures.TO;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import firstcert.app.coord.Auditor.Report;
import firstcert.app.db.Db;
import firstcert.app.db.JobResults;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.fixtures.DamagedTiles;
import firstcert.app.fixtures.Faults;
import firstcert.app.fixtures.FixtureServer;
import firstcert.app.fixtures.SavedLog;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.TestDb;
import firstcert.ct.CheckpointInvalidException;
import firstcert.ct.HttpTileSource;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LeafDecoder.Rejected;
import firstcert.ct.LogEntry;
import firstcert.ct.LogFiles;
import firstcert.ct.MalformedEntryException.Reason;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Replays of the saved tiles, audited with the log's own checkpoint and hash tiles. */
class AuditorIT {
  private static final int TILES = (int) (TO - FROM);
  private static final LogFiles FILES = SavedLog.filesIn(PipelineFixtures.ROOT);

  private final short log = TestDb.STORE.logId(LOG);

  /** A finished job of the five tiles, in two units. */
  private long job(TileSource source) {
    long job =
        JobPlanner.createReplayJob(
            TestDb.DB, TestDb.PROVENANCE, List.of(new LogRange(log, FROM * 256, TO * 256)));
    // The planner makes units of 64 tiles; two are needed to see a hole between them.
    TestDb.execute("UPDATE work_units SET end_idx = end_idx - 256 WHERE job_id = " + job);
    TestDb.execute(
        """
        INSERT INTO work_units (job_id, log_id, start_idx, end_idx, done_upto, state)
        SELECT job_id, log_id, end_idx, end_idx + 256, end_idx, 'pending' FROM work_units
        WHERE job_id = %d
        """
            .formatted(job));
    try (Db connection = TestDb.openForHeartbeats();
        Heartbeater h =
            new Heartbeater(
                new LeaseRepository(connection, Duration.ofSeconds(10)), Duration.ofSeconds(3))) {
      new Worker(PipelineFixtures.pipeline(8, 4), TestDb.STORE, TestDb.LEASES, h, "a", 2)
          .run(job, source, Map.of(log, LOG));
    }
    return job;
  }

  private Report audit(long job) {
    return audit(job, FILES);
  }

  private Report audit(long job, LogFiles files) {
    return new Auditor(TestDb.DB, files).audit(job, Map.of(log, LOG));
  }

  private static List<String> verdicts(long job) {
    return TestDb.query(
        "SELECT root_ok, checkpoint_size FROM unit_audits JOIN work_units USING (unit_id)"
            + " WHERE job_id = ? ORDER BY start_idx",
        job);
  }

  private static void onFirstUnit(String sql, long job) {
    TestDb.execute(
        sql.formatted("(SELECT min(unit_id) FROM work_units WHERE job_id = " + job + ")"));
  }

  @Test
  void aFinishedJobIsProven() {
    long job = job(TILE_FILES);
    Report r = audit(job);
    assertTrue(r.passed(), r.toString());
    assertEquals(List.of(), r.problems());
    assertEquals(2, r.units());
    assertEquals(2, r.rootOkUnits());
    assertEquals(TILES, r.tiles().proven());
    assertEquals(TILES, r.tiles().all());
    assertEquals(new JobResults(TestDb.DB).digest(job), r.digest());
    assertTrue(r.digest().alerts() > 0);
    assertEquals(1_945_694_849L, r.proofs().getFirst().checkpoint().treeSize());
    assertEquals(List.of("t 1945694849", "t 1945694849"), verdicts(job));
    // One row for each commit.
    assertEquals(
        List.of(FROM + " 4", (TO - 1) + " 1"),
        TestDb.query(
            "SELECT first_tile, cardinality(roots) FROM tile_roots JOIN work_units USING (unit_id)"
                + " WHERE job_id = ? ORDER BY 1",
            job));
    assertEquals(
        1,
        TestDb.number(
            "SELECT count(*) FROM checkpoints WHERE log_id = ? AND tree_size = 1945694849",
            (int) log));
  }

  /** Three tiles that the log's server sends broken, each in another way (R51). */
  @Test
  void brokenTilesAreRejectedAndNamedAndTheRestIsProven(@TempDir Path dir) throws Exception {
    List<Long> broken = List.of(FROM, FROM + 2, FROM + 4);
    DamagedTiles.write(new SavedLog(PipelineFixtures.ROOT.resolve(LOG.name())), broken, dir);
    long job;
    try (HttpClient http = HttpClient.newHttpClient();
        FixtureServer server = FixtureServer.start(PipelineFixtures.ROOT, dir, 0, Faults.NONE)) {
      TileClient client = new TileClient(http, Duration.ofSeconds(5), "test");
      URI base = URI.create("http://localhost:" + server.port() + "/");
      job = job(HttpTileSource.at(client, base));
    }

    // Exactly the entries that the file beside the tiles names, with their reasons.
    JsonNode expected = new ObjectMapper().readTree(dir.resolve("expected.json").toFile());
    List<String> entries = new ArrayList<>();
    for (JsonNode tile : expected.path("tiles")) {
      for (int i = 0; i < tile.path("rejected").intValue(); i++) {
        entries.add(
            (tile.path("first_rejected_entry").longValue() + i)
                + " "
                + tile.path("reason_code").intValue());
      }
    }
    assertEquals(1 + 128 + 1, entries.size());
    assertEquals(
        entries,
        TestDb.query(
            "SELECT entry_idx, reason FROM rejected_entries WHERE job_id = ? ORDER BY 1", job));
    JobResults.Audit counts = new JobResults(TestDb.DB).audit(job);
    assertTrue(counts.ok(), counts.toString());
    assertEquals(entries.size(), counts.rejected());

    // The signed log has other content, so the audit must fail, and name these three tiles.
    Report r = audit(job);
    assertFalse(r.passed());
    assertEquals(0, r.gaps());
    assertEquals(2, r.tiles().withoutRoot());
    assertEquals(1, r.tiles().wrong());
    assertEquals(TILES - 3, r.tiles().proven());
    assertEquals(3, r.problems().size());
    for (int i = 0; i < 3; i++) {
      assertTrue(r.problems().get(i).contains("tile " + broken.get(i) + " "), r.toString());
    }
  }

  @Test
  void aTileThatIsMissingIsAGap() {
    long job = job(TILE_FILES);
    TestDb.execute(
        "DELETE FROM alerts WHERE job_id = %d AND entry_idx >= %d AND entry_idx < %d"
            .formatted(job, FROM * 256, FROM * 256 + 256));
    onFirstUnit("UPDATE unit_audits SET processed = processed - 256 WHERE unit_id = %s", job);
    Report r = audit(job);
    assertFalse(r.passed());
    assertEquals(1, r.gaps());
    // What was processed is still what the log has; only the count tells.
    assertEquals(TILES, r.tiles().proven());
  }

  @Test
  void aChangedRootFails() {
    long job = job(TILE_FILES);
    onFirstUnit(
        "UPDATE tile_roots SET roots[2] = set_byte(roots[2], 7, 255 - get_byte(roots[2], 7))"
            + " WHERE unit_id = %s",
        job);
    Report r = audit(job);
    assertFalse(r.passed());
    assertEquals(0, r.gaps());
    assertEquals(1, r.tiles().wrong());
    assertEquals(TILES - 1, r.tiles().proven());
    assertEquals(1, r.rootOkUnits());
    assertTrue(
        r.problems().getFirst().endsWith("tile " + (FROM + 1) + " has another root in the log"),
        r.problems().toString());
    assertEquals(List.of("f 1945694849", "t 1945694849"), verdicts(job));
  }

  /** Two tiles in the wrong places: every entry is counted, but not as the log has them. */
  @Test
  void tilesInTheWrongPlaceFail() {
    long job =
        job((l, tile, width) -> {
          long other = tile == FROM ? FROM + 1 : tile == FROM + 1 ? FROM : tile;
          return PipelineFixtures.moved(TILE_FILES.fetch(l, other, width), tile - other, false);
        });
    Report r = audit(job);
    assertEquals(0, r.gaps());
    assertEquals(2, r.tiles().wrong());
    assertFalse(r.passed());
  }

  @Test
  void aTileWithoutARootIsReportedAndNotPassed() {
    long job =
        job((l, tile, width) -> {
          DecodedTile d = TILE_FILES.fetch(l, tile, width);
          if (tile != FROM + 2) {
            return d;
          }
          // As the decoder reports an entry of more than 64 KiB.
          Rejected big = new Rejected(Reason.OVERSIZED, 0, tile * 256 + 9, 1);
          List<LogEntry> rest = new ArrayList<>(d.entries());
          rest.remove(9);
          return new DecodedTile(rest, List.of(big), d.bytes());
        });
    Report r = audit(job);
    assertEquals(0, r.gaps());
    assertEquals(1, r.tiles().withoutRoot());
    assertEquals(TILES - 1, r.tiles().proven());
    assertFalse(r.passed());
    assertEquals(List.of("f 1945694849", "t 1945694849"), verdicts(job));
  }

  @Test
  void aJobFromBeforeRootsWereStoredDoesNotPass() {
    long job = job(TILE_FILES);
    onFirstUnit("DELETE FROM tile_roots WHERE unit_id = %s", job);
    Report r = audit(job);
    assertEquals(0, r.gaps());
    assertEquals(4, r.tiles().notAvailable());
    assertFalse(r.passed());
    assertTrue(r.problems().getFirst().contains("roots not available"), r.problems().toString());
    // Not proven is not the same as wrong.
    assertEquals(List.of("null 1945694849", "t 1945694849"), verdicts(job));
  }

  @Test
  void openUnitsAndHolesAreGaps() {
    long job = job(TILE_FILES);
    onFirstUnit(
        "UPDATE work_units SET state = 'pending', done_upto = start_idx + 512 WHERE unit_id = %s",
        job);
    Report open = audit(job);
    assertEquals(1, open.gaps());
    assertEquals(3, open.tiles().proven());
    assertFalse(open.passed());

    long hole = job(TILE_FILES);
    onFirstUnit(
        "UPDATE work_units SET end_idx = end_idx - 256, done_upto = end_idx - 256 WHERE unit_id = %s",
        hole);
    onFirstUnit(
        "UPDATE unit_audits SET processed = processed - 256, range_size = range_size - 256"
            + " WHERE unit_id = %s",
        hole);
    Report r = audit(hole);
    assertEquals(1, r.gaps());
    assertTrue(r.problems().getFirst().contains("begins at"), r.problems().toString());
    assertFalse(r.passed());
    assertFalse(audit(TestDb.newJob()).passed());
  }

  @Test
  void aCheckpointThatTheLogHasNotSignedStopsTheAudit() {
    long job = job(TILE_FILES);
    LogFiles forged =
        (l, path) -> {
          byte[] content = FILES.read(l, path);
          return path.equals("checkpoint")
              ? new String(content, StandardCharsets.UTF_8)
                  .replace("1945694849", "1945694850")
                  .getBytes(StandardCharsets.UTF_8)
              : content;
        };
    assertThrows(CheckpointInvalidException.class, () -> audit(job, forged));
    assertEquals(List.of("null null", "null null"), verdicts(job));
  }
}
