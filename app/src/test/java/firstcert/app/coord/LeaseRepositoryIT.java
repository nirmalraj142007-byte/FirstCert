package firstcert.app.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.coord.LeaseRepository.Beat;
import firstcert.app.db.Db;
import firstcert.app.db.DbException;
import firstcert.app.db.FencedCommitException;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.Rejected;
import firstcert.app.pipeline.TestDb;
import firstcert.ct.MalformedEntryException;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Two workers against a real PostgreSQL; a lease runs out because the test sets it back. */
class LeaseRepositoryIT {
  private static final int UNIT = JobPlanner.UNIT_ENTRIES;

  private final LeaseRepository leases = TestDb.LEASES;

  private static long job(int units) {
    return JobPlanner.createReplayJob(
        TestDb.DB, TestDb.PROVENANCE, List.of(new LogRange((short) 1, 0, (long) units * UNIT)));
  }

  private Lease claim(long job, String worker) {
    return leases.claim(job, worker).orElseThrow();
  }

  static void expire(Lease l) {
    TestDb.execute(
        "UPDATE work_units SET lease_expires_at = now() - interval '1 s' WHERE unit_id = "
            + l.unitId());
  }

  private static AlertCandidate alert(String domain, long index) {
    return new AlertCandidate(
        "log", index, new byte[] {(byte) index}, 0, domain, domain, domain, null, 5);
  }

  private static Rejected rejected(long index) {
    return new Rejected("log", index, 1, MalformedEntryException.Reason.BAD_DER, "x");
  }

  /** Everything a commit may change. */
  private static List<String> stored(long job) {
    return TestDb.query(
        """
        SELECT 'unit', unit_id::text, done_upto, state, lease_epoch, owner
        FROM work_units WHERE job_id = ?
        UNION ALL
        SELECT 'alert', name, entry_idx, '', epoch, committed_by FROM alerts WHERE job_id = ?
        UNION ALL
        SELECT 'rejected', '', entry_idx, '', 0, '' FROM rejected_entries WHERE job_id = ?
        ORDER BY 1, 2, 3
        """,
        job,
        job,
        job);
  }

  @Test
  void twoWorkersGetDifferentUnits() {
    long job = job(2);
    // The first claim is still open in its own transaction: the second one must not wait for it.
    try (Db other = TestDb.openSeparate()) {
      LeaseRepository second = new LeaseRepository(other, Duration.ofSeconds(10));
      Lease b =
          TestDb.DB.transaction(c -> {
            try (PreparedStatement s =
                c.prepareStatement(
                    "SELECT 1 FROM work_units WHERE job_id = ? ORDER BY unit_id LIMIT 1"
                        + " FOR UPDATE")) {
              s.setLong(1, job);
              s.execute();
            }
            return second.claim(job, "b").orElseThrow();
          });
      Lease a = claim(job, "a");
      assertEquals(new Lease(a.unitId(), job, (short) 1, 0, UNIT, 0, 1, "a"), a);
      assertEquals(new Lease(a.unitId() + 1, job, (short) 1, UNIT, 2 * UNIT, UNIT, 1, "b"), b);
      assertEquals(Optional.empty(), leases.claim(job, "a"));
      assertEquals(Optional.empty(), second.claim(job, "c"));
    }
  }

  @Test
  void aLeaseLastsTenSecondsByTheClockOfTheDatabase() {
    long job = job(1);
    claim(job, "a");
    assertEquals(
        List.of("leased 10.000000"),
        TestDb.query(
            "SELECT state, extract(epoch FROM lease_expires_at - updated_at) FROM work_units"
                + " WHERE job_id = ?",
            job));
  }

  /** The old worker wakes up after another one has taken its unit. */
  @Test
  void anExpiredUnitIsClaimedWithTheNextEpochAndTheOldHolderIsFenced() {
    long job = job(1);
    Lease old = claim(job, "old");
    leases.commit(
        old, 0, 1024, 1023, List.of(alert("one.com", 1)), List.of(rejected(2)), List.of());
    assertEquals(Optional.empty(), leases.claim(job, "new"));
    expire(old);

    Lease now = claim(job, "new");
    assertEquals(new Lease(old.unitId(), job, (short) 1, 0, UNIT, 1024, 2, "new"), now);
    List<String> before = stored(job);

    // Both have the same progress, so only the epoch tells them apart.
    FencedCommitException e =
        assertThrows(
            FencedCommitException.class,
            () ->
                leases.commit(
                    old,
                    1024,
                    2048,
                    2048 - 1024,
                    List.of(alert("two.com", 1025)),
                    List.of(rejected(1026)),
                    List.of()));
    assertTrue(
        String.valueOf(e.getMessage()).contains("unit " + old.unitId() + " is not at epoch 1"));
    assertEquals(List.of(Beat.LOST), leases.heartbeat(List.of(old)));
    leases.release(old);
    assertEquals(before, stored(job));
    assertEquals(Optional.empty(), leases.claim(job, "third"), "release must not free it");

    assertEquals(List.of(Beat.KEPT), leases.heartbeat(List.of(now)));
    leases.commit(
        now, 1024, UNIT, UNIT - 1024, List.of(alert("two.com", 1025)), List.of(), List.of());
    assertEquals(
        List.of(
            "alert one.com 1  1 old",
            "alert two.com 1025  2 new",
            "rejected  2  0 ",
            "unit " + old.unitId() + " " + UNIT + " done 2 new"),
        stored(job));
    // Also after the end.
    assertThrows(
        FencedCommitException.class,
        () -> leases.commit(old, 1024, UNIT, UNIT - 1024, List.of(), List.of(), List.of()));
  }

  /** The epoch decides, not the time. */
  @Test
  void aLateCommitIsAcceptedAsLongAsNobodyHasClaimedTheUnit() {
    long job = job(1);
    Lease l = claim(job, "a");
    expire(l);
    leases.commit(l, 0, 1024, 1024, List.of(alert("late.com", 1)), List.of(), List.of());
    assertEquals(1024, TestDb.doneUpto(l));
    assertEquals(1, TestDb.alerts(job));
    // A late heartbeat too, and then the unit is held again.
    assertEquals(List.of(Beat.KEPT), leases.heartbeat(List.of(l)));
    assertEquals(Optional.empty(), leases.claim(job, "b"));
  }

  /** The slow commit of one unit must not cost the other units their leases. */
  @Test
  void oneStatementBeatsForAllUnitsAndWaitsForNone() {
    long job = job(4);
    Lease kept = claim(job, "a");
    Lease busy = claim(job, "a");
    Lease lost = claim(job, "a");
    expire(lost);
    Lease again = claim(job, "a"); // the same unit and worker, with the next epoch
    assertEquals(lost.unitId(), again.unitId());
    try (Db other = TestDb.openSeparate()) {
      LeaseRepository second = new LeaseRepository(other, Duration.ofSeconds(30));
      TestDb.DB.transaction(c -> {
        try (PreparedStatement s =
            c.prepareStatement("SELECT 1 FROM work_units WHERE unit_id = ? FOR UPDATE")) {
          s.setLong(1, busy.unitId());
          s.execute();
        }
        long start = System.nanoTime();
        assertEquals(
            List.of(Beat.LOST, Beat.BUSY, Beat.KEPT, Beat.KEPT),
            second.heartbeat(List.of(lost, busy, again, kept)));
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(1).toNanos());
        return true;
      });
      assertEquals(
          List.of("30.000000", "10.000000", "30.000000"),
          TestDb.query(
              "SELECT extract(epoch FROM lease_expires_at - updated_at) FROM work_units"
                  + " WHERE job_id = ? AND state = 'leased' ORDER BY unit_id",
              job));
      assertEquals(List.of(), second.heartbeat(List.of()));
    }
  }

  /** Two workers did the unit, and one of them did a part again that it could not commit. */
  @Test
  void everyCommitAddsItsCountsToTheAudit() {
    long job = job(1);
    String audit = "SELECT processed, rejected, range_size FROM unit_audits WHERE unit_id = ?";
    Lease old = claim(job, "old");
    assertEquals(List.of(), TestDb.query(audit, old.unitId()));
    leases.commit(old, 0, 1024, 1023, List.of(), List.of(rejected(2)), List.of());
    leases.commit(old, 1024, 2048, 1024, List.of(), List.of(), List.of());
    assertEquals(List.of("2047 1 null"), TestDb.query(audit, old.unitId()));
    expire(old);
    Lease now = claim(job, "new");
    leases.commit(now, 2048, 4096, 2048, List.of(), List.of(), List.of());
    assertThrows(
        FencedCommitException.class,
        () -> leases.commit(old, 2048, 3072, 1024, List.of(), List.of(rejected(2050)), List.of()));
    assertEquals(List.of("4095 1 null"), TestDb.query(audit, old.unitId()));
    Rejected many =
        new Rejected("log", 5000, 100, MalformedEntryException.Reason.TRUNCATED, "the rest");
    leases.commit(now, 4096, UNIT, UNIT - 4096 - 100, List.of(), List.of(many), List.of());
    assertEquals(List.of((UNIT - 101) + " 101 " + UNIT), TestDb.query(audit, old.unitId()));
  }

  /** Two processes can have the same name, for example on the same machine. */
  @Test
  void workersWithTheSameNameAreKeptApart() {
    long job = job(1);
    Lease old = claim(job, "same");
    expire(old);
    claim(job, "same");
    assertEquals(List.of(Beat.LOST), leases.heartbeat(List.of(old)));
    assertThrows(
        FencedCommitException.class,
        () -> leases.commit(old, 0, 256, 256, List.of(), List.of(), List.of()));
  }

  @Test
  void aReleasedUnitIsClaimedAtOnceWithItsProgress() {
    long job = job(1);
    Lease l = claim(job, "a");
    leases.commit(l, 0, 512, 512, List.of(), List.of(), List.of());
    leases.release(l);
    Lease next = claim(job, "b");
    assertEquals(2, next.epoch());
    assertEquals(512, next.doneUpto());
  }

  @Test
  void aDoneUnitIsNeverClaimed() {
    long job = job(1);
    Lease l = claim(job, "a");
    leases.commit(l, 0, UNIT, UNIT, List.of(), List.of(), List.of());
    leases.release(l);
    expire(l);
    assertEquals(Optional.empty(), leases.claim(job, "b"));
  }

  @Test
  void progressOnlyMovesForwardAndStaysInTheUnit() {
    long job = job(2);
    Lease l = claim(job, "a");
    leases.commit(l, 0, 1024, 1024, List.of(), List.of(), List.of());
    long[][] bad = {{1024, 512}, {1024, 1024}, {1024, UNIT + 256}, {1024, -256}};
    for (long[] p : bad) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              leases.commit(
                  l, p[0], p[1], p[1] - p[0], List.of(alert("a.com", 1)), List.of(), List.of()));
    }
    // A wrong end in the process: the table itself refuses it.
    Lease tooLong = new Lease(l.unitId(), job, (short) 1, 0, 2 * UNIT, 1024, l.epoch(), l.owner());
    assertThrows(
        DbException.class,
        () ->
            leases.commit(
                tooLong,
                1024,
                UNIT + 256,
                UNIT + 256 - 1024,
                List.of(alert("a.com", 1)),
                List.of(),
                List.of()));
    // Progress that is not the stored one.
    for (long old : new long[] {0, 2048}) {
      assertThrows(
          FencedCommitException.class,
          () ->
              leases.commit(
                  l, old, 4096, 4096 - old, List.of(alert("a.com", 1)), List.of(), List.of()));
    }
    assertEquals(1024, TestDb.doneUpto(l));
    assertEquals(0, TestDb.alerts(job));
  }

  /** They have no expiry, however old they are. */
  @Test
  void theUnitsOfATailAreNeverClaimed() {
    long job = TestDb.newJob();
    Lease local = leases.openLocal(job, (short) 1, 0, 1024);
    assertEquals(Optional.empty(), leases.claim(job, "a"));
    leases.commit(local, 0, 512, 512, List.of(), List.of(), List.of());
    assertEquals(Optional.empty(), leases.claim(job, "a"));
    assertEquals(512, leases.openLocal(job, (short) 1, 0, 1024).doneUpto());
  }

  @Test
  void aClaimUsesTheIndexOfUnfinishedUnits() {
    long job = job(2_000);
    TestDb.execute("UPDATE work_units SET state = 'done' WHERE job_id = " + job);
    TestDb.execute("ANALYZE work_units");
    String plan =
        String.join(
            "\n",
            TestDb.query(
                "EXPLAIN SELECT unit_id FROM work_units WHERE job_id = "
                    + job
                    + " AND (state = 'pending' OR (state = 'leased' AND lease_expires_at < now()))"
                    + " ORDER BY unit_id LIMIT 1 FOR UPDATE SKIP LOCKED"));
    assertTrue(plan.contains("work_units_claimable"), plan);
  }
}
