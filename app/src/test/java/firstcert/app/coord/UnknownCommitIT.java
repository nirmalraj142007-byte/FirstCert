package firstcert.app.coord;

import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.db.Db;
import firstcert.app.db.Db.Work;
import firstcert.app.db.FencedCommitException;
import firstcert.app.db.JobResults;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.DbProxy;
import firstcert.app.pipeline.DbProxy.Cut;
import firstcert.app.pipeline.Metrics;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.Rejected;
import firstcert.app.pipeline.RunStats;
import firstcert.app.pipeline.TestDb;
import firstcert.ct.MalformedEntryException;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The connection to a real PostgreSQL breaks at the worst moments (R11). */
class UnknownCommitIT {
  private static final short LOG_ID = 1;
  private static final int UNIT_TILES = JobPlanner.UNIT_ENTRIES / 256;

  private final DbProxy proxy = TestDb.proxy();
  private final Db db = TestDb.openVia(proxy);
  private final LeaseRepository leases = new LeaseRepository(db, Duration.ofSeconds(10));

  @AfterEach
  void close() throws IOException {
    db.close();
    proxy.close();
  }

  private static long job(long tiles) {
    return JobPlanner.createReplayJob(
        TestDb.DB, TestDb.PROVENANCE, List.of(new LogRange(LOG_ID, 0, tiles * 256)));
  }

  private void commit(Lease l, long from) {
    commit(leases, l, from);
  }

  private static void commit(LeaseRepository leases, Lease l, long from) {
    leases.commit(
        l,
        from,
        from + 1024,
        1023,
        List.of(
            new AlertCandidate(
                "log", from, new byte[] {1}, 0, "a.com", "a.com", from + ".com", null, 5)),
        List.of(new Rejected("log", from + 1, 1, MalformedEntryException.Reason.BAD_DER, "x")),
        List.of(new byte[32], new byte[32], new byte[32], new byte[32]));
  }

  /** Progress, epoch, and how often everything was stored and counted. */
  private static String stored(Lease l) {
    return TestDb.query(
            """
            SELECT done_upto, lease_epoch, a.processed, a.rejected,
              (SELECT count(*) FROM alerts x WHERE x.job_id = u.job_id),
              (SELECT count(*) FROM rejected_entries x WHERE x.job_id = u.job_id),
              (SELECT count(*) FROM tile_roots x WHERE x.unit_id = u.unit_id)
            FROM work_units u LEFT JOIN unit_audits a USING (unit_id) WHERE u.unit_id = ?
            """,
            l.unitId())
        .getFirst();
  }

  private void cutNext(Cut cut) {
    AtomicBoolean first = new AtomicBoolean(true);
    proxy.plan(() -> first.getAndSet(false) ? cut : Cut.NONE);
  }

  /** The dangerous case: without the check the repetition would take itself for a fenced worker. */
  @Test
  void aCommitWhoseAnswerIsLostCountsOnce() {
    Lease l = leases.claim(job(UNIT_TILES), "a").orElseThrow();
    String[] whenCut = new String[1];
    proxy.afterStored(() -> whenCut[0] = stored(l));
    cutNext(Cut.AFTER);
    commit(l, 0);
    assertEquals(1, proxy.cuts());
    assertEquals("1024 1 1023 1 1 1 1", whenCut[0], "stored before the connection was cut");
    assertEquals("1024 1 1023 1 1 1 1", stored(l), "and not once more by the repetition");
    commit(l, 1024); // the worker goes on with the same lease
    assertEquals("2048 1 2046 2 2 2 2", stored(l));
  }

  /** The network goes silent at the COMMIT: nothing is closed, and nothing arrives any more. */
  @ParameterizedTest
  @EnumSource(names = {"SILENT_BEFORE", "SILENT_AFTER"})
  void aCommitIntoSilenceIsGivenUpAndCountsOnce(Cut silence) {
    try (Db impatient = TestDb.openVia(proxy, Duration.ofSeconds(2))) {
      LeaseRepository waits2s = new LeaseRepository(impatient, Duration.ofSeconds(10));
      Lease l = waits2s.claim(job(4), "w").orElseThrow();
      cutNext(silence);
      long start = System.nanoTime();
      commit(waits2s, l, 0);
      long millis = (System.nanoTime() - start) / 1_000_000;
      assertTrue(millis >= 1_900 && millis < 15_000, "took " + millis + " ms");
      assertEquals(1, proxy.cuts());
      assertEquals("1024 1 1023 1 1 1 1", stored(l));
    }
  }

  /** What a worker really gets: no answer may take longer to give up than the longest statement. */
  @Test
  void everyPoolWatchesItsConnections() {
    String keepalive =
        "SELECT current_setting('tcp_keepalives_idle') || ' ' || current_setting('tcp_keepalives_count')";
    record Settings(int socketMillis, String serverKeepalive) {}
    Work<Settings> read =
        c -> {
          try (PreparedStatement s = c.prepareStatement(keepalive);
              ResultSet r = s.executeQuery()) {
            r.next();
            return new Settings(c.getNetworkTimeout(), r.getString(1));
          }
        };
    assertEquals(new Settings(60_000, "30 3"), TestDb.DB.transaction(read));
    assertTrue(60 > LeaseRepository.COMMIT_TIMEOUT_SECONDS);
    try (Db beats = TestDb.openForHeartbeats()) {
      assertEquals(new Settings(3_000, "30 3"), beats.transaction(read));
    }
  }

  @Test
  void aCommitThatNeverArrivedIsRepeated() {
    Lease l = leases.claim(job(UNIT_TILES), "a").orElseThrow();
    cutNext(Cut.BEFORE);
    commit(l, 0);
    assertEquals(1, proxy.cuts());
    assertEquals("1024 1 1023 1 1 1 1", stored(l));
  }

  /** Both in turn: the first repetition is lost as well, and only the third attempt learns it. */
  @Test
  void theDoubtOutlivesAFailedRepetition() {
    Lease l = leases.claim(job(UNIT_TILES), "a").orElseThrow();
    AtomicInteger commits = new AtomicInteger();
    proxy.plan(() ->
        switch (commits.getAndIncrement()) {
          case 0 -> Cut.AFTER;
          case 1 -> Cut.BEFORE;
          default -> Cut.NONE;
        });
    commit(l, 0);
    assertEquals(2, proxy.cuts());
    assertEquals("1024 1 1023 1 1 1 1", stored(l));
  }

  /** Our commit was stored, but the unit belongs to somebody else by the time we look. */
  @Test
  void anotherWorkerInBetweenFencesUs() {
    Lease l = leases.claim(job(UNIT_TILES), "a").orElseThrow();
    Lease[] next = new Lease[1];
    proxy.afterStored(() -> {
      LeaseRepositoryIT.expire(l);
      next[0] = TestDb.LEASES.claim(l.jobId(), "b").orElseThrow();
    });
    cutNext(Cut.AFTER);
    assertThrows(FencedCommitException.class, () -> commit(l, 0));
    assertEquals(1024, next[0].doneUpto(), "the new holder goes on after our commit");
    assertEquals("1024 2 1023 1 1 1 1", stored(l));
  }

  @Test
  void aFencedCommitIsNotRepeated() {
    Lease l = leases.claim(job(UNIT_TILES), "a").orElseThrow();
    commit(l, 0);
    AtomicInteger commits = new AtomicInteger();
    proxy.plan(() -> {
      commits.incrementAndGet();
      return Cut.NONE;
    });
    long before = Metrics.total("retries");
    // The same step again, without any doubt about the first one.
    assertThrows(FencedCommitException.class, () -> commit(l, 0));
    assertEquals(before, Metrics.total("retries"));
    assertEquals(0, commits.get());
    assertEquals("1024 1 1023 1 1 1 1", stored(l));
  }

  private RunStats work(long job, Heartbeater h, LeaseRepository leases) {
    Worker w = new Worker(PipelineFixtures.pipeline(8, 4), new JobStore(db), leases, h, "a", 4);
    return w.run(job, PipelineFixtures.DISTINCT, Map.of(LOG_ID, LOG));
  }

  private static void assertSameAsUndisturbed(long job, long tiles) {
    long reference = job(tiles);
    try (Db beats = TestDb.openForHeartbeats();
        Heartbeater h =
            new Heartbeater(
                new LeaseRepository(beats, Duration.ofSeconds(10)), Duration.ofSeconds(2))) {
      new Worker(PipelineFixtures.pipeline(8, 4), TestDb.STORE, TestDb.LEASES, h, "r", 4)
          .run(reference, PipelineFixtures.DISTINCT, Map.of(LOG_ID, LOG));
    }
    JobResults results = new JobResults(TestDb.DB);
    assertTrue(results.digest(reference).alerts() > 0);
    assertEquals(results.digest(reference), results.digest(job));
    assertTrue(results.audit(job).ok(), results.audit(job).toString());
    assertEquals(
        tiles * 256,
        TestDb.number(
            "SELECT sum(processed + rejected) FROM unit_audits JOIN work_units USING (unit_id)"
                + " WHERE job_id = ?",
            job));
  }

  /** Every fourth COMMIT of claims, progress and the end of the job is cut, in turn either way. */
  @Test
  void aWholeJobWithCutsGivesTheSameResult() {
    long job = job(6 * UNIT_TILES);
    AtomicInteger commits = new AtomicInteger();
    proxy.plan(() -> {
      int n = commits.incrementAndGet();
      return n % 4 != 0 ? Cut.NONE : n % 8 == 0 ? Cut.BEFORE : Cut.AFTER;
    });
    Duration lease = Duration.ofSeconds(2); // the units of lost claims come back soon
    try (Db beats = TestDb.openForHeartbeats();
        Heartbeater h =
            new Heartbeater(new LeaseRepository(beats, lease), Duration.ofMillis(300))) {
      work(job, h, new LeaseRepository(db, lease));
    }
    assertTrue(proxy.cuts() > 15, "cuts " + proxy.cuts());
    assertSameAsUndisturbed(job, 6 * UNIT_TILES);
    System.out.printf("%d of %d commits cut, result unchanged%n", proxy.cuts(), commits.get());
  }

  /** Claims, commits and heartbeats all fail for three seconds; no lease is lost in that time. */
  @Test
  void aShortOutageOfTheDatabaseIsSurvived() throws Exception {
    long tiles = 8 * UNIT_TILES;
    long job = job(tiles);
    Duration lease = Duration.ofSeconds(10);
    try (Db beats = TestDb.openForHeartbeatsVia(proxy);
        Heartbeater h = new Heartbeater(new LeaseRepository(beats, lease), Duration.ofSeconds(1))) {
      CompletableFuture<RunStats> run =
          CompletableFuture.supplyAsync(() -> work(job, h, new LeaseRepository(db, lease)));
      while (TestDb.number("SELECT max(done_upto) FROM work_units WHERE job_id = ?", job) == 0) {
        Thread.sleep(2);
      }
      proxy.down(true);
      long atCut = progress(job);
      Thread.sleep(3_000);
      long during = progress(job);
      proxy.down(false);
      run.get(60, TimeUnit.SECONDS);
      assertTrue(during < tiles * 256, "the outage came too late to test anything");
      assertTrue(during - atCut <= 16L * 1024, "progress without a database");
    }
    assertSameAsUndisturbed(job, tiles);
  }

  private static long progress(long job) {
    return TestDb.number("SELECT sum(done_upto - start_idx) FROM work_units WHERE job_id = ?", job);
  }
}
