package firstcert.app.pipeline;

import static firstcert.app.pipeline.PipelineFixtures.FROM;
import static firstcert.app.pipeline.PipelineFixtures.LOG;
import static firstcert.app.pipeline.PipelineFixtures.TILE_FILES;
import static firstcert.app.pipeline.PipelineFixtures.TO;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.coord.JobPlanner;
import firstcert.app.coord.Lease;
import firstcert.app.db.DbException;
import firstcert.app.db.FencedCommitException;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.db.JobStore.ReplayJob;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.app.pipeline.PipelineFixtures.CollectingSink;
import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.watchlist.Watchlist;
import firstcert.ct.FileTileSource;
import firstcert.ct.MalformedEntryException;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Commits against a real PostgreSQL. */
class JdbcSinkIT {
  private static final long START = FROM * 256;
  private static final long END = TO * 256;
  private static final double FLOOR = 0.1;

  private final Pipeline pipeline = PipelineFixtures.pipeline(8, 4);
  private final UnitRunner runner = new UnitRunner(pipeline, TestDb.LEASES);
  private final long job = TestDb.newJob();

  @Test
  void aReplayStoresOneAlertPerCertificateBrandAndDomain() {
    Lease unit = TestDb.unit(job, FROM, TO);
    RunStats stats = runner.run(TILE_FILES, LOG, unit);

    CollectingSink all = new CollectingSink();
    pipeline.run(TILE_FILES, LOG, FROM, TO, all);
    long distinct =
        all.alerts.stream()
            .filter(a -> a.score() >= FLOOR)
            .map(a -> List.of(ByteBuffer.wrap(a.leafHash()), a.brandId(), a.registrable()))
            .distinct()
            .count();
    assertEquals(all.alerts.size(), stats.alerts());
    assertTrue(distinct > 0);
    assertEquals(distinct, TestDb.alerts(job));
    assertEquals(
        List.of("done " + END + " local 0"),
        TestDb.query(
            "SELECT state, done_upto, owner, lease_epoch FROM work_units WHERE job_id = ?", job));

    // The span, applied to what the name looks like, gives the brand, or the misspelt token.
    assertEquals(
        distinct,
        TestDb.number(
            """
            SELECT count(*) FROM alerts a JOIN jobs j USING (job_id)
            JOIN brands b ON b.watchlist_sha = j.watchlist_sha AND b.brand_id = a.brand_id
            WHERE a.job_id = ? AND a.epoch = 0 AND a.committed_by = 'local' AND a.detector = 0
              AND a.ct_day = (a.ct_time AT TIME ZONE 'UTC')::date
              AND a.score >= 0.1 AND a.match_type BETWEEN 1 AND 3
              AND (a.match_type = 1) = (b.label = substr(
                    coalesce(a.skeleton, a.name), a.span_start + 1, a.span_end - a.span_start))
            """,
            job));
  }

  @Test
  void aReplayIsFoundByItsWholeRangeOfEveryLogItsWatchlistAndItsScorer() {
    Provenance same = TestDb.PROVENANCE;
    // Logs that no other test uses, and three units for the first one.
    LogRange first = new LogRange((short) 901, 256, 256 + 150 * 256);
    LogRange second = new LogRange((short) 902, 0, 512);
    long both = JobPlanner.createReplayJob(TestDb.DB, same, List.of(first, second));
    assertEquals(Optional.of(new ReplayJob(both, false)), find(same, first, second));
    assertEquals(Optional.of(new ReplayJob(both, false)), find(same, second, first));
    assertEquals(Optional.empty(), find(same, first));
    assertEquals(Optional.empty(), find(same, second));
    assertEquals(Optional.empty(), find(same, first, second, new LogRange((short) 903, 0, 256)));
    assertEquals(Optional.empty(), find(same, first, new LogRange((short) 902, 0, 256))); // shorter
    assertEquals(Optional.empty(), find(same, new LogRange((short) 901, 256, 65 * 256), second));

    // A finished job is preferred to a newer one that is not.
    assertEquals(false, TestDb.STORE.finishJob(both));
    TestDb.execute("UPDATE work_units SET state = 'done' WHERE job_id = " + both);
    assertEquals(true, TestDb.STORE.finishJob(both));
    JobPlanner.createReplayJob(TestDb.DB, same, List.of(first, second));
    assertEquals(Optional.of(new ReplayJob(both, true)), find(same, first, second));

    Provenance otherScorer = new Provenance(same.watchlist(), null, new byte[32], same.run());
    assertEquals(Optional.empty(), find(otherScorer, first, second));
    Watchlist w = same.watchlist();
    Watchlist fewer = new Watchlist(w.brands().subList(0, 9), "TEST", w.trancoFileSha256());
    Provenance otherWatchlist = new Provenance(fewer, null, same.scorerSha(), same.run());
    assertEquals(Optional.empty(), find(otherWatchlist, first, second));
    Provenance allDetectors =
        new Provenance(same.watchlist(), null, same.scorerSha(), same.run(), "firstcert,pc:100");
    assertEquals(Optional.empty(), find(allDetectors, first, second));
    long all = JobPlanner.createReplayJob(TestDb.DB, allDetectors, List.of(first, second));
    assertEquals(Optional.of(new ReplayJob(all, false)), find(allDetectors, first, second));
    assertEquals("firstcert,pc:100", TestDb.STORE.job(all).orElseThrow().detectors());
    assertEquals("firstcert", TestDb.STORE.job(both).orElseThrow().detectors());
    assertEquals(Optional.of(new ReplayJob(both, true)), find(same, first, second));
    // Jobs from before alerts were scored: this one and the unfinished one.
    TestDb.execute("UPDATE jobs SET scorer_sha = NULL WHERE job_id >= " + both);
    assertEquals(Optional.empty(), find(same, first, second));
  }

  private static Optional<ReplayJob> find(Provenance p, LogRange... ranges) {
    return TestDb.STORE.findReplay(p, List.of(ranges));
  }

  @Test
  void replayingAFinishedRangeAddsNothing() {
    runner.run(TILE_FILES, LOG, TestDb.unit(job, FROM, TO));
    List<String> before = rows(job);

    Lease again = TestDb.unit(job, FROM, TO);
    assertEquals(END, again.doneUpto());
    assertEquals(0, runner.run(TILE_FILES, LOG, again).entries());
    assertEquals(before, rows(job));
  }

  /** Here every alert is inserted a second time, and only the unique key stops it. */
  @Test
  void replayingAfterAResetAddsNothing() {
    Lease unit = TestDb.unit(job, FROM, TO);
    runner.run(TILE_FILES, LOG, unit);
    List<String> before = rows(job);
    assertTrue(!before.isEmpty());

    TestDb.execute("UPDATE work_units SET done_upto = start_idx WHERE unit_id = " + unit.unitId());
    TestDb.execute("DELETE FROM tile_roots WHERE unit_id = " + unit.unitId());
    Lease reset = TestDb.unit(job, FROM, TO);
    assertEquals(START, reset.doneUpto());
    assertEquals(256 * (TO - FROM), runner.run(TILE_FILES, LOG, reset).entries());
    assertEquals(before, rows(job));
    assertEquals(END, TestDb.doneUpto(unit));
  }

  @Test
  void theStoredAlertsDoNotDependOnTiming() {
    new UnitRunner(PipelineFixtures.pipeline(1, 1), TestDb.LEASES)
        .run(TILE_FILES, LOG, TestDb.unit(job, FROM, TO));
    for (int i = 0; i < 5; i++) {
      long other = TestDb.newJob();
      runner.run(TILE_FILES, LOG, TestDb.unit(other, FROM, TO));
      assertEquals(rows(job), rows(other));
    }
  }

  @Test
  void aCommitWithAnotherEpochIsFenced() {
    Lease unit = TestDb.unit(job, FROM, TO);
    Lease other = withEpoch(unit, 1);
    JdbcAlertSink sink = sink(other);
    assertThrows(
        FencedCommitException.class,
        () ->
            sink.commit(
                START,
                START + 1024,
                1024,
                List.of(alert("paypal-a.com", 1)),
                List.of(),
                List.of()));
    assertEquals(START, TestDb.doneUpto(unit));
    assertEquals(0, TestDb.alerts(job));

    // The same through the pipeline, which reports it as the cause.
    PipelineException e =
        assertThrows(PipelineException.class, () -> runner.run(TILE_FILES, LOG, other));
    assertEquals(Reason.SINK_FAILED, e.reason());
    assertInstanceOf(FencedCommitException.class, e.getCause());
    assertEquals(START, TestDb.doneUpto(unit));
    assertEquals(0, TestDb.alerts(job));
  }

  @Test
  void aCommitFromOldProgressIsFenced() {
    Lease unit = TestDb.unit(job, FROM, TO);
    JdbcAlertSink sink = sink(unit);
    sink.commit(START, START + 1024, 1024, List.of(alert("paypal-a.com", 1)), List.of(), List.of());
    assertThrows(
        FencedCommitException.class,
        () ->
            sink.commit(
                START,
                START + 1024,
                1024,
                List.of(alert("paypal-b.com", 2)),
                List.of(),
                List.of()));
    assertEquals(START + 1024, TestDb.doneUpto(unit));
    assertEquals(1, TestDb.alerts(job));
  }

  /** PostgreSQL itself refuses one of the alerts, after others of the batch went in. */
  @Test
  void aFailedInsertChangesNeitherProgressNorAlerts() {
    Lease unit = TestDb.unit(job, FROM, TO);
    JdbcAlertSink sink = sink(unit);
    sink.commit(
        START, START + 1024, 1024, List.of(alert("paypal-first.com", 1)), List.of(), List.of());
    TestDb.execute(
        "ALTER TABLE alerts ADD CONSTRAINT refused CHECK (name <> 'paypal-refused.com')");
    long retries = Metrics.total("retries");
    try {
      DbException e =
          assertThrows(
              DbException.class,
              () ->
                  sink.commit(
                      START + 1024,
                      END,
                      256,
                      List.of(alert("paypal-ok.com", 2), alert("paypal-refused.com", 3)),
                      List.of(rejected(START + 1030, 1, "x")),
                      List.of()));
      assertEquals(DbException.Reason.TRANSACTION_FAILED, e.reason());
      assertEquals(retries, Metrics.total("retries"), "this error stays");
      assertInstanceOf(java.sql.SQLException.class, e.getCause());
      assertEquals(START + 1024, TestDb.doneUpto(unit));
      assertEquals(
          List.of("paypal-first.com"),
          TestDb.query("SELECT name FROM alerts WHERE job_id = ?", job));
      assertEquals(0, TestDb.number("SELECT count(*) FROM rejected_entries WHERE job_id = ?", job));
    } finally {
      TestDb.execute("ALTER TABLE alerts DROP CONSTRAINT refused");
    }
  }

  /** Tile 5 is held back while everything else that may run does. */
  @Test
  void progressNeverPassesALateTile() throws InterruptedException {
    int tiles = 300;
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger fetched = new AtomicInteger();
    TileSource source =
        (log, tile, width) -> {
          fetched.incrementAndGet();
          if (tile == 5) {
            awaitQuietly(release);
          }
          return PipelineFixtures.ENDLESS.fetch(log, tile, width);
        };
    Lease unit = TestDb.unit(job, 0, tiles);
    AtomicLong entries = new AtomicLong();
    Thread run =
        Thread.ofPlatform()
            .daemon()
            .start(() -> entries.set(runner.run(source, LOG, unit).entries()));

    // Tiles 0 to 3 are committed, 4 waits for its group, and the window begins at 4.
    int most = 4 + JdbcAlertSink.WINDOW_TILES;
    awaitTrue(() -> fetched.get() == most && TestDb.doneUpto(unit) == 4 * 256);
    Thread.sleep(500);
    assertEquals(most, fetched.get(), "fetching must stop while the tile is missing");
    assertEquals(4 * 256, TestDb.doneUpto(unit));

    release.countDown();
    assertTrue(run.join(Duration.ofSeconds(60)));
    assertEquals(256L * tiles, entries.get());
    assertEquals(256L * tiles, TestDb.doneUpto(unit));
  }

  /** The alerts of one certificate arrive in any order; the same one must win. */
  @Test
  void theBestNameOfACertificateIsKept() {
    List<AlertCandidate> alerts =
        new ArrayList<>(
            List.of(
                alert("a.paypal.example.com", 1, 1, 0), // label index 1
                alert("x-paypal.example.com", 1, 0, 2), // later start
                alert("paypal-b.example.com", 1, 0, 0), // later name
                alert("paypal-a.example.com", 1, 0, 0)));
    for (int i = 0; i < 24; i++) {
      Collections.shuffle(alerts);
      long j = TestDb.newJob();
      sink(TestDb.unit(j, FROM, TO))
          .commit(START, START + 1024, 1024, alerts, List.of(), List.of());
      assertEquals(
          List.of("paypal-a.example.com 0 6"),
          TestDb.query("SELECT name, span_start, span_end FROM alerts WHERE job_id = ?", j));
    }
  }

  /** Even when the better kind of match is in a later label or name. */
  @Test
  void anExactMatchWinsOverATypoAndTheSmallerDistanceOverTheLarger() {
    AlertCandidate far = typo("a-far.example.com", 0, 2);
    AlertCandidate near = typo("b-near.example.com", 1, 1);
    AlertCandidate exact = alert("z.y.x-paypal.example.com", 1, 2, 2);
    for (List<AlertCandidate> alerts :
        List.of(
            List.of(far, near, exact),
            List.of(exact, near, far),
            List.of(near, far),
            List.of(far, near))) {
      long j = TestDb.newJob();
      sink(TestDb.unit(j, FROM, TO))
          .commit(START, START + 1024, 1024, alerts, List.of(), List.of());
      assertEquals(
          List.of(alerts.contains(exact) ? exact.name() + " 1" : near.name() + " 2"),
          TestDb.query("SELECT name, match_type FROM alerts WHERE job_id = ?", j));
    }
  }

  private static AlertCandidate typo(String name, int label, int distance) {
    AlertCandidate a = alert(name, 1);
    return new AlertCandidate(
        a.log(),
        a.entryIndex(),
        a.leafHash(),
        a.ctTimeMillis(),
        a.name(),
        a.skeleton(),
        a.registrable(),
        new Match(3, label, 0, 5, MatchType.TYPO, distance),
        a.score());
  }

  /** Whatever its kind, and only if it reaches the floor. */
  @Test
  void theHighestScoreOfACertificateIsKeptIfItReachesTheFloor() {
    AlertCandidate exact = withScore(alert("a-paypal.example.com", 1), 0.4);
    AlertCandidate typo = withScore(typo("b-paypa1.example.com", 0, 1), 0.6);
    AlertCandidate atTheFloor = withScore(alert("c-paypal.example.com", 2), FLOOR);
    AlertCandidate below = withScore(alert("d-paypal.example.com", 3), 0.0999);
    for (List<AlertCandidate> alerts :
        List.of(List.of(exact, typo, atTheFloor, below), List.of(below, atTheFloor, typo, exact))) {
      long j = TestDb.newJob();
      sink(TestDb.unit(j, FROM, TO))
          .commit(START, START + 1024, 1024, alerts, List.of(), List.of());
      assertEquals(
          List.of("b-paypa1.example.com 0.6", "c-paypal.example.com 0.1"),
          TestDb.query("SELECT name, score FROM alerts WHERE job_id = ? ORDER BY name", j));
    }
  }

  /** The UNIQUE key would let two NULLs pass, so alerts without a brand have the id -1. */
  @Test
  void oneAlertWithoutABrandPerCertificateAndDomain() {
    Lease unit = TestDb.unit(job, FROM, TO);
    AlertCandidate brand = withScore(alert("a-paypal.example.com", 1), 0.4);
    AlertCandidate low = withoutBrand(withScore(alert("b.example.com", 1), 0.5));
    AlertCandidate high = withoutBrand(withScore(alert("c.example.com", 1), 0.7));
    AlertCandidate other = withoutBrand(withScore(alert("d.example.com", 2), 0.2));
    AlertCandidate below = withoutBrand(withScore(alert("e.example.com", 3), 0.05));
    sink(unit)
        .commit(
            START,
            START + 1024,
            1024,
            List.of(low, brand, high, other, below),
            List.of(),
            List.of());
    List<String> expected =
        List.of("a-paypal.example.com 3 1 t", "c.example.com -1 null f", "d.example.com -1 null f");
    String stored =
        "SELECT name, brand_id, match_type, coalesce(span_start, span_end) IS NOT NULL FROM alerts"
            + " WHERE job_id = ? ORDER BY name";
    assertEquals(expected, TestDb.query(stored, job));
    // The same certificate again, from another log or after a restart.
    sink(TestDb.unit(job, FROM + 4, TO + 4))
        .commit(START + 1024, START + 2048, 1024, List.of(high, other), List.of(), List.of());
    assertEquals(expected, TestDb.query(stored, job));
  }

  /** Three suspicious domains in one certificate: each can be the phishing site. */
  @Test
  void everyDomainOfACertificateIsStored() {
    Lease unit = TestDb.unit(job, FROM, TO + 3);
    List<AlertCandidate> alerts = new ArrayList<>();
    for (String domain : List.of("one.com", "two.net", "three.org")) {
      alerts.add(ofDomain(withoutBrand(withScore(alert("low." + domain, 1), 0.3)), domain));
      alerts.add(ofDomain(withoutBrand(withScore(alert("high." + domain, 1), 0.6)), domain));
    }
    // The same for a brand that is in two of the domains.
    alerts.add(ofDomain(alert("paypal.one.com", 1), "one.com"));
    alerts.add(ofDomain(alert("paypal.two.net", 1), "two.net"));
    JdbcAlertSink sink = sink(unit);
    sink.commit(START, START + 1024, 1024, alerts, List.of(), List.of());
    List<String> expected =
        List.of(
            "high.one.com one.com -1",
            "high.three.org three.org -1",
            "high.two.net two.net -1",
            "paypal.one.com one.com 3",
            "paypal.two.net two.net 3");
    String stored = "SELECT name, registrable, brand_id FROM alerts WHERE job_id = ? ORDER BY name";
    assertEquals(expected, TestDb.query(stored, job));
    // The key of the table lets no second row in.
    sink.commit(START + 1024, START + 2048, 1024, alerts, List.of(), List.of());
    assertEquals(expected, TestDb.query(stored, job));
  }

  private static AlertCandidate ofDomain(AlertCandidate a, String registrable) {
    return new AlertCandidate(
        a.log(),
        a.entryIndex(),
        a.leafHash(),
        a.ctTimeMillis(),
        a.name(),
        a.skeleton(),
        registrable,
        a.match(),
        a.score());
  }

  private static AlertCandidate withoutBrand(AlertCandidate a) {
    return new AlertCandidate(
        a.log(),
        a.entryIndex(),
        a.leafHash(),
        a.ctTimeMillis(),
        a.name(),
        a.skeleton(),
        a.registrable(),
        null,
        a.score());
  }

  private static AlertCandidate withScore(AlertCandidate a, double score) {
    return new AlertCandidate(
        a.log(),
        a.entryIndex(),
        a.leafHash(),
        a.ctTimeMillis(),
        a.name(),
        a.skeleton(),
        a.registrable(),
        a.match(),
        score);
  }

  @Test
  void aLookalikeKeepsItsSkeletonAndTheSpanRefersToIt() {
    // Cyrillic a: the ASCII form of the name does not contain the brand.
    NormalizedName n =
        assertInstanceOf(
                Normalized.class, new Normalizer().normalize("www.my-xn.p\u0430ypal-login.com"))
            .name();
    Match m =
        PipelineFixtures.INDEX.match(n).stream()
            .filter(x -> brand(x.brandId()).equals("paypal"))
            .findFirst()
            .orElseThrow();
    AlertCandidate a =
        new AlertCandidate(
            LOG.name(), START, new byte[] {1}, 0, n.ascii(), n.skeleton(), n.registrable(), m, 1);
    sink(TestDb.unit(job, FROM, TO))
        .commit(
            START, START + 1024, 1024, List.of(a, alert("paypal-a.com", 2)), List.of(), List.of());
    assertEquals(
        List.of(n.ascii() + " www.my-xn.paypal-login.com paypal", "paypal-a.com null paypal"),
        TestDb.query(
            """
            SELECT name, skeleton,
                   substr(coalesce(skeleton, name), span_start + 1, span_end - span_start)
            FROM alerts WHERE job_id = ? ORDER BY alert_id
            """,
            job));
    assertTrue(n.ascii().contains("xn--"), n.ascii());
  }

  @Test
  void aTimeThatPostgresCannotStoreIsLeftOut() {
    List<AlertCandidate> alerts = new ArrayList<>();
    for (long millis : new long[] {Long.MIN_VALUE, -1, 0, Long.MAX_VALUE}) {
      Match m = new Match(0, 0, 0, 1, MatchType.EXACT, 0);
      byte[] leaf = {(byte) alerts.size()};
      alerts.add(
          new AlertCandidate(LOG.name(), START, leaf, millis, "a.com", "a.com", "a.com", m, 1));
    }
    sink(TestDb.unit(job, FROM, TO))
        .commit(START, START + 1024, 1024, alerts, List.of(), List.of());
    assertEquals(
        List.of("null", "null", "1970-01-01", "null"),
        TestDb.query("SELECT ct_day FROM alerts WHERE job_id = ? ORDER BY leaf_hash", job));
  }

  @Test
  void everyEntryAfterAFramingErrorHasARow(@TempDir Path dir) throws IOException {
    Path good = PipelineFixtures.ROOT.resolve(LOG.name());
    Path file = dir.resolve(LOG.name()).resolve(TileClient.dataTilePath(0, 256));
    Files.createDirectories(file.getParent());
    byte[] tile = Files.readAllBytes(good.resolve(TileClient.dataTilePath(FROM, 256)));
    Files.write(file, Arrays.copyOf(tile, tile.length / 2));
    TileSource cut = new FileTileSource(dir);
    int intact = cut.fetch(LOG, 0, 256).entries().size();
    assertTrue(intact > 0 && intact < 255);

    Lease unit = TestDb.unit(job, 0, 1);
    RunStats stats = runner.run(cut, LOG, unit);
    assertEquals(256 - intact, stats.rejected());
    assertEquals(256, TestDb.doneUpto(unit));
    assertEquals(
        List.of((256 - intact) + " " + intact + " 255 1 1"),
        TestDb.query(
            """
            SELECT count(*), min(entry_idx), max(entry_idx), min(reason), max(reason)
            FROM rejected_entries WHERE job_id = ? AND detail LIKE 'at byte %'
            """,
            job));
  }

  @Test
  void theDetailOfARejectedEntryIsMadeStorable() {
    String emoji = "\uD83D\uDE00";
    sink(TestDb.unit(job, FROM, TO))
        .commit(
            START,
            START + 1024,
            1020,
            List.of(),
            List.of(
                rejected(START, 1, "a\0b\0"),
                rejected(START + 1, 1, "half \uD83D pair"),
                rejected(START + 2, 2, emoji.repeat(300))),
            List.of());
    assertEquals(
        List.of("ab", "half ? pair", emoji.repeat(200), emoji.repeat(200)),
        TestDb.query(
            "SELECT detail FROM rejected_entries WHERE job_id = ? ORDER BY entry_idx", job));
  }

  @Test
  void aUnitCannotBeOpenedWithAnotherEnd() {
    TestDb.unit(job, FROM, TO);
    DbException e = assertThrows(DbException.class, () -> TestDb.unit(job, FROM, TO + 1));
    assertEquals(DbException.Reason.CONFLICTING_ROW, e.reason());
  }

  @Test
  void theCommitThatReachesTheEndMakesTheUnitDone() {
    Lease unit = TestDb.unit(job, FROM, TO);
    String state = "SELECT state FROM work_units WHERE unit_id = ?";
    JdbcAlertSink sink = sink(unit);
    sink.commit(START, START + 1024, 1024, List.of(), List.of(), List.of());
    assertEquals(List.of("leased"), TestDb.query(state, unit.unitId()));
    assertEquals(false, TestDb.STORE.finishJob(job));
    sink.commit(START + 1024, END, 256, List.of(), List.of(), List.of());
    assertEquals(List.of("done"), TestDb.query(state, unit.unitId()));
    assertEquals(true, TestDb.STORE.finishJob(job));
  }

  @Test
  void logsAndWatchlistsAreStoredOnce() {
    TestDb.newJob();
    assertEquals(TestDb.STORE.logId(LOG), TestDb.STORE.logId(LOG));
    assertEquals(1, TestDb.number("SELECT count(*) FROM logs WHERE name = ?", LOG.name()));
    assertEquals(1, TestDb.number("SELECT count(*) FROM watchlists"));
    assertEquals(
        PipelineFixtures.INDEX.watchlist().brands().size(),
        TestDb.number("SELECT count(*) FROM brands"));
    assertEquals(
        List.of("replay local test-sha"),
        TestDb.query("SELECT kind, env, git_sha FROM jobs WHERE job_id = ?", job));
  }

  private static JdbcAlertSink sink(Lease unit) {
    return new JdbcAlertSink(TestDb.LEASES, unit, a -> a.score() >= FLOOR, () -> {});
  }

  /** The alerts of a job without the columns that differ between jobs. */
  private static List<String> rows(long job) {
    return TestDb.query(
        """
        SELECT detector, encode(leaf_hash, 'hex'), log_id, entry_idx, ct_time, ct_day, name,
               skeleton, registrable, brand_id, match_type, span_start, span_end, score, epoch
        FROM alerts WHERE job_id = ? ORDER BY leaf_hash, brand_id, registrable
        """,
        job);
  }

  private static String brand(int id) {
    return PipelineFixtures.INDEX.watchlist().brands().get(id).label();
  }

  private static Lease withEpoch(Lease u, long epoch) {
    return new Lease(
        u.unitId(), u.jobId(), u.logId(), u.startIdx(), u.endIdx(), u.doneUpto(), epoch, u.owner());
  }

  private static AlertCandidate alert(String name, int certificate) {
    return alert(name, certificate, 0, 0);
  }

  private static AlertCandidate alert(String name, int certificate, int label, int start) {
    return new AlertCandidate(
        LOG.name(),
        START + certificate,
        new byte[] {(byte) certificate},
        1_800_000_000_000L,
        name,
        name,
        "example.com",
        new Match(3, label, start, start + 6, MatchType.EXACT, 0),
        0.5);
  }

  private static Rejected rejected(long index, int count, String detail) {
    return new Rejected(LOG.name(), index, count, MalformedEntryException.Reason.BAD_DER, detail);
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "condition not reached");
      Thread.sleep(10);
    }
  }
}
