package firstcert.app.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.app.pipeline.TestDb;
import java.util.List;
import org.junit.jupiter.api.Test;

/** V5__alert_key_and_open_units.sql on a schema that already has data. */
class AlertKeyMigrationIT {
  @Test
  void alertsKeepTheirRowsAndOldReplayUnitsBecomeClaimable() {
    TestDb.migrate("v5", "4");
    TestDb.execute("INSERT INTO v5.jobs (job_id, kind) VALUES (1, 'replay'), (2, 'live')");
    TestDb.execute(
        """
        INSERT INTO v5.work_units (unit_id, job_id, log_id, start_idx, end_idx, done_upto, state)
        VALUES (1, 1, 1, 0, 1024, 256, 'leased'), (2, 1, 1, 1024, 2048, 2048, 'leased'),
               (3, 1, 1, 2048, 3072, 3072, 'done'), (4, 2, 1, 0, 1024, 256, 'leased')
        """);
    String alert =
        "INSERT INTO v5.alerts (job_id, leaf_hash, brand_id, registrable) VALUES (1, 'x', -1, %s)";
    TestDb.execute(alert.formatted("'a.com'"));
    assertThrows(DbException.class, () -> TestDb.execute(alert.formatted("'b.com'")));

    TestDb.migrate("v5", "5");
    assertEquals(
        List.of("1 pending 256", "2 done 2048", "3 done 3072", "4 leased 256"),
        TestDb.query("SELECT unit_id, state, done_upto FROM v5.work_units ORDER BY unit_id"));
    TestDb.execute(alert.formatted("'b.com'"));
    assertThrows(DbException.class, () -> TestDb.execute(alert.formatted("'b.com'")));
    assertThrows(DbException.class, () -> TestDb.execute(alert.formatted("NULL")));
    assertEquals(
        List.of("a.com", "b.com"),
        TestDb.query("SELECT registrable FROM v5.alerts ORDER BY alert_id"));
  }
}
