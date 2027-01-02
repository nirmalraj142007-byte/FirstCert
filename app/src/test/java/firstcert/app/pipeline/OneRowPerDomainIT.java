package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.coord.Lease;
import firstcert.app.db.FencedCommitException;
import firstcert.app.detect.Detectors;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Of the detectors that FirstCert is compared with, a work unit keeps the best alert of each domain
 * and day, and that must not depend on who processed what (amendment 6).
 */
class OneRowPerDomainIT {
  private static final long NOON = 1_798_718_400_000L; // 2026-12-31T12:00:00Z
  private static final long DAY = 86_400_000L;
  private static final int TILES = 64;
  private static final int ENTRIES = TILES * 256;

  private static AlertCandidate alert(int detector, long entry, long time, String name, int score) {
    String domain = name.substring(name.indexOf('.') + 1);
    byte[] leaf = {(byte) (entry >> 16), (byte) (entry >> 8), (byte) entry};
    return new AlertCandidate(
        (short) detector, "log", entry, leaf, time, name, name, domain, null, score);
  }

  private static List<String> rows(long job) {
    return TestDb.query(
        "SELECT detector, registrable, ct_day, score::int, entry_idx, name FROM alerts WHERE job_id = ?"
            + " ORDER BY 1, 2, 3, 4, 5, 6",
        job);
  }

  private static void commit(Lease unit, long from, long to, List<AlertCandidate> alerts) {
    new JdbcAlertSink(TestDb.LEASES, unit, a -> true, () -> {})
        .commit(
            from,
            to,
            to - from,
            alerts.stream().filter(a -> a.entryIndex() >= from && a.entryIndex() < to).toList(),
            List.of(),
            List.of());
  }

  /** Random alerts, and workers that come and go after commits of random sizes. */
  @Test
  void theRowsDoNotDependOnTheCommitsOrTheWorkers() {
    Random random = new Random(20270102);
    for (int round = 0; round < 10; round++) {
      List<AlertCandidate> alerts = new ArrayList<>();
      for (int i = 0; i < 300; i++) {
        long entry = random.nextInt(ENTRIES);
        long time = NOON + (entry < ENTRIES / 2 ? 0 : DAY);
        String name = "n" + random.nextInt(4) + ".d" + random.nextInt(8) + ".com";
        alerts.add(alert(1 + random.nextInt(3), entry, time, name, 100 + random.nextInt(4)));
      }
      // The best score, then the first entry, then the first name.
      TreeMap<String, AlertCandidate> best = new TreeMap<>();
      for (AlertCandidate a : alerts) {
        best.merge(
            a.detector() + " " + a.registrable() + " " + a.ctDay(),
            a,
            (x, y) -> {
              int byScore = Double.compare(y.score(), x.score());
              int byEntry = Long.compare(x.entryIndex(), y.entryIndex());
              int order =
                  byScore != 0 ? byScore : byEntry != 0 ? byEntry : x.name().compareTo(y.name());
              return order <= 0 ? x : y;
            });
      }
      List<String> expected =
          best.entrySet().stream()
              .map(e ->
                  e.getKey()
                      + " "
                      + (int) e.getValue().score()
                      + " "
                      + e.getValue().entryIndex()
                      + " "
                      + e.getValue().name())
              .toList();
      for (int run = 0; run < 3; run++) {
        long job = TestDb.newJob();
        Lease unit = TestDb.unit(job, 0, TILES);
        long from = 0;
        while (from < ENTRIES) {
          long to = run == 0 ? ENTRIES : Math.min(ENTRIES, from + 256L * (1 + random.nextInt(9)));
          commit(unit, from, to, alerts);
          if (random.nextBoolean()) { // another worker takes the unit
            TestDb.execute(
                "UPDATE work_units SET lease_epoch = lease_epoch + 1 WHERE unit_id = "
                    + unit.unitId());
            Lease lost = unit;
            long next = to;
            if (next < ENTRIES) {
              assertThrows(FencedCommitException.class, () -> commit(lost, next, ENTRIES, alerts));
            }
            unit =
                new Lease(
                    unit.unitId(), job, unit.logId(), 0, ENTRIES, to, unit.epoch() + 1, "next");
          }
          from = to;
        }
        assertEquals(expected, rows(job));
      }
    }
  }

  @Test
  void twoUnitsDoNotTouchEachOthersRowsAndFirstCertKeepsEveryCertificate() {
    long job = TestDb.newJob();
    Lease first = TestDb.unit(job, 0, TILES);
    Lease second = TestDb.unit(job, TILES, 2 * TILES);
    List<AlertCandidate> alerts =
        List.of(
            alert(1, 1, NOON, "a.one.com", 100),
            alert(1, ENTRIES + 1, NOON, "b.one.com", 130),
            alert(0, 2, NOON, "a.one.com", 3),
            alert(0, 3, NOON, "a.one.com", 4));
    commit(second, ENTRIES, 2 * ENTRIES, alerts);
    commit(first, 0, ENTRIES, alerts);
    assertEquals(
        List.of(
            "0 one.com 2026-12-31 3 2 a.one.com",
            "0 one.com 2026-12-31 4 3 a.one.com",
            "1 one.com 2026-12-31 100 1 a.one.com",
            "1 one.com 2026-12-31 130 " + (ENTRIES + 1) + " b.one.com"),
        rows(job));
  }

  /** A log may give a time that the database cannot store; the day is then unknown, not new. */
  @Test
  void certificatesWithoutADayShareOneRow() {
    long job = TestDb.newJob();
    Lease unit = TestDb.unit(job, 0, TILES);
    List<AlertCandidate> alerts =
        List.of(
            alert(2, 1, -1, "a.one.com", 120),
            alert(2, 300, Long.MAX_VALUE, "b.one.com", 125),
            alert(2, 600, -5, "c.one.com", 125));
    commit(unit, 0, 256, alerts);
    commit(unit, 256, 512, alerts);
    commit(unit, 512, ENTRIES, alerts);
    assertEquals(List.of("2 one.com null 125 300 b.one.com"), rows(job));
  }

  /** The whole way: real tiles through all detectors, with one thread and with several. */
  @Test
  void aReplayWithAllDetectorsDoesNotDependOnTiming() {
    List<List<String>> results = new ArrayList<>();
    for (int threads : List.of(1, 4, 4)) {
      Pipeline pipeline =
          new Pipeline(
              Detectors.of(
                  "firstcert,pc:65,pc_top500:65,dnstwist",
                  new CertificateMatcher(PipelineFixtures.INDEX, PipelineFixtures.SCORER),
                  Path.of("../baselines/top500/top500-v1.txt"),
                  Path.of("../baselines/dnstwist/permutations-v1.txt.gz")),
              threads * 2,
              threads,
              PipelineFixtures.SCOPE);
      long job = TestDb.newJob();
      new UnitRunner(pipeline, TestDb.LEASES)
          .run(PipelineFixtures.DISTINCT, PipelineFixtures.LOG, TestDb.unit(job, 0, 24));
      results.add(rows(job));
      for (int detector : List.of(1, 2)) {
        assertTrue(
            TestDb.number(
                    "SELECT count(*) FROM alerts WHERE detector = ? AND job_id = ?", detector, job)
                > 0);
      }
      assertEquals(
          0,
          TestDb.number(
              """
              SELECT count(*) FROM (SELECT 1 FROM alerts WHERE job_id = ? AND detector > 0
              GROUP BY detector, registrable, ct_day HAVING count(*) > 1) twice
              """,
              job));
    }
    assertEquals(results.get(0), results.get(1));
    assertEquals(results.get(0), results.get(2));
  }
}
