package firstcert.app.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.app.coord.Lease;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.TestDb;
import java.util.List;
import org.junit.jupiter.api.Test;

/** V4__leases.sql against a real PostgreSQL. */
class LeasesMigrationIT {
  @Test
  void progressStaysInsideTheUnit() {
    Lease unit = TestDb.unit(TestDb.newJob(), PipelineFixtures.FROM, PipelineFixtures.FROM + 2);
    String update = "UPDATE work_units SET done_upto = %s WHERE unit_id = " + unit.unitId();
    for (String progress : List.of("start_idx - 1", "end_idx + 1")) {
      assertThrows(DbException.class, () -> TestDb.execute(update.formatted(progress)));
    }
    TestDb.execute(update.formatted("end_idx"));
  }

  @Test
  void aUnitIsAuditedOnce() {
    String insert = "INSERT INTO unit_audits (unit_id, processed, root_ok) VALUES (-1, 5, true)";
    TestDb.execute(insert);
    assertThrows(DbException.class, () -> TestDb.execute(insert));
    assertEquals(1, TestDb.number("SELECT count(audited_at) FROM unit_audits WHERE unit_id = -1"));
  }

  @Test
  void onlyUnfinishedUnitsAreInTheIndexOfClaimableOnes() {
    assertEquals(
        List.of("(state <> 'done'::text)"),
        TestDb.query(
            """
            SELECT pg_get_expr(indpred, indrelid) FROM pg_index
            WHERE indexrelid = 'work_units_claimable'::regclass
            """));
  }
}
