package firstcert.app.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.app.pipeline.TestDb;
import java.util.List;
import org.junit.jupiter.api.Test;

/** V7: every job that exists already has run FirstCert alone. */
class DetectorsMigrationIT {
  @Test
  void oldJobsAreJobsOfFirstCert() {
    TestDb.migrate("v7", "6");
    TestDb.execute("INSERT INTO v7.jobs (job_id, kind) VALUES (1, 'replay')");
    TestDb.migrate("v7", "7");
    TestDb.execute("INSERT INTO v7.jobs (job_id, kind, detectors) VALUES (2, 'replay', 'pc:90')");
    assertEquals(
        List.of("1 firstcert", "2 pc:90"),
        TestDb.query("SELECT job_id, detectors FROM v7.jobs ORDER BY 1"));
    String none = "INSERT INTO v7.jobs (job_id, kind, detectors) VALUES (3, 'replay', '')";
    assertThrows(DbException.class, () -> TestDb.execute(none));
  }
}
