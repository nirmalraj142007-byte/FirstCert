package firstcert.app.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.db.Db;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.pipeline.TestDb;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Leases of two seconds instead of ten, against a real PostgreSQL. */
class HeartbeaterIT {
  private static final Duration LEASE = Duration.ofSeconds(2);

  private final Db connection = TestDb.openForHeartbeats();
  private final LeaseRepository leases = new LeaseRepository(TestDb.DB, LEASE);
  private final Heartbeater heartbeater =
      new Heartbeater(new LeaseRepository(connection, LEASE), Duration.ofMillis(150));
  private final AtomicInteger lost = new AtomicInteger();
  private final long job =
      JobPlanner.createReplayJob(
          TestDb.DB, TestDb.PROVENANCE, List.of(new LogRange((short) 1, 0, 1024)));

  @AfterEach
  void close() {
    heartbeater.close();
    connection.close();
  }

  private Lease claim(String worker) {
    return leases.claim(job, worker).orElseThrow();
  }

  private Heartbeater.Held hold(Lease l) {
    return heartbeater.hold(l, System.nanoTime(), lost::incrementAndGet);
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "condition not reached");
      Thread.sleep(10);
    }
  }

  @Test
  void aHeldLeaseOutlivesItsFirstExpiryAndAClosedOneDoesNot() throws InterruptedException {
    try (var _ = hold(claim("a"))) {
      Thread.sleep(3_500);
      assertEquals(Optional.empty(), leases.claim(job, "b"));
      assertEquals(0, lost.get());
    }
    Thread.sleep(2_200);
    assertEquals(2, claim("b").epoch());
    Thread.sleep(1_000);
    assertEquals(0, lost.get(), "a closed lease is not reported as lost");
  }

  /** Long before the time without a heartbeat, 8 s here, would tell. */
  @Test
  void aLeaseTakenByAnotherWorkerIsReportedOnceAtTheNextHeartbeat() throws InterruptedException {
    Duration lease = Duration.ofSeconds(10);
    try (Heartbeater h =
        new Heartbeater(new LeaseRepository(connection, lease), Duration.ofMillis(150))) {
      Lease a = new LeaseRepository(TestDb.DB, lease).claim(job, "a").orElseThrow();
      h.hold(a, System.nanoTime(), lost::incrementAndGet);
      // In one statement, so that no heartbeat comes in between.
      TestDb.execute(
          "UPDATE work_units SET owner = 'b', lease_epoch = lease_epoch + 1 WHERE unit_id = "
              + a.unitId());
      long start = System.nanoTime();
      awaitTrue(() -> lost.get() == 1);
      assertTrue(System.nanoTime() - start < Duration.ofSeconds(5).toNanos());
      Thread.sleep(1_000);
      assertEquals(1, lost.get());
    }
  }

  /** The heartbeat hangs for longer than the limit; the watch must not wait for it. */
  @Test
  void aLeaseWithoutASuccessfulHeartbeatCountsAsLostAfterFourFifthsOfItsTime()
      throws InterruptedException {
    Lease a = claim("a");
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch locked = new CountDownLatch(1);
    Thread blocker =
        Thread.ofVirtual()
            .start(() ->
                TestDb.DB.transaction(c -> {
                  try (PreparedStatement s =
                      c.prepareStatement("SELECT 1 FROM work_units WHERE unit_id = ? FOR UPDATE")) {
                    s.setLong(1, a.unitId());
                    s.execute();
                  }
                  locked.countDown();
                  try {
                    return release.await(30, java.util.concurrent.TimeUnit.SECONDS);
                  } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                  }
                }));
    locked.await();
    long start = System.nanoTime();
    hold(a);
    awaitTrue(() -> lost.get() == 1);
    long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
    assertTrue(millis >= 1_600 && millis < 5_000, millis + " ms");
    release.countDown();
    blocker.join();
    Thread.sleep(1_000);
    assertEquals(1, lost.get());
  }

  /** One failed heartbeat: the row is locked until its timeout, and the next one succeeds. */
  @Test
  void aFailedHeartbeatAloneIsNoLoss() throws InterruptedException {
    Duration lease = Duration.ofSeconds(10);
    LeaseRepository longer = new LeaseRepository(TestDb.DB, lease);
    try (Heartbeater h =
        new Heartbeater(new LeaseRepository(connection, lease), Duration.ofMillis(200))) {
      Lease a = longer.claim(job, "a").orElseThrow();
      TestDb.DB.transaction(c -> {
        try (PreparedStatement s =
            c.prepareStatement("SELECT 1 FROM work_units WHERE unit_id = ? FOR UPDATE")) {
          s.setLong(1, a.unitId());
          s.execute();
        }
        h.hold(a, System.nanoTime(), lost::incrementAndGet);
        try (PreparedStatement s = c.prepareStatement("SELECT pg_sleep(3)")) {
          return s.execute();
        }
      });
      String beats =
          "SELECT extract(epoch FROM updated_at) * 1000 FROM work_units WHERE job_id = ?";
      List<String> first = TestDb.query(beats, job);
      awaitTrue(() -> !TestDb.query(beats, job).equals(first));
      assertEquals(0, lost.get());
    }
  }

  @Test
  void busyCommitsDoNotHoldHeartbeatsUp() throws InterruptedException {
    Lease a = claim("a");
    List<Thread> busy = new ArrayList<>();
    CountDownLatch started = new CountDownLatch(10);
    for (int i = 0; i < 10; i++) { // every connection of the pool
      busy.add(
          Thread.ofVirtual()
              .start(() ->
                  TestDb.DB.transaction(c -> {
                    started.countDown();
                    try (PreparedStatement s = c.prepareStatement("SELECT pg_sleep(4)")) {
                      return s.execute();
                    }
                  })));
    }
    hold(a);
    started.await();
    for (Thread t : busy) {
      t.join();
    }
    assertEquals(0, lost.get());
    assertEquals(Optional.empty(), leases.claim(job, "b"));
  }

  /** Its heartbeats all succeed. The other unit makes progress. */
  @Test
  void aUnitWithoutACommitIsGivenUpAndCanBeClaimed() throws InterruptedException {
    long two =
        JobPlanner.createReplayJob(
            TestDb.DB,
            TestDb.PROVENANCE,
            List.of(new LogRange((short) 1, 0, 1024), new LogRange((short) 2, 0, 1024)));
    AtomicInteger busyLost = new AtomicInteger();
    try (Heartbeater h =
        new Heartbeater(
            new LeaseRepository(connection, LEASE),
            Duration.ofMillis(150),
            Duration.ofMillis(2_500))) {
      Lease stuck = leases.claim(two, "a").orElseThrow();
      long start = System.nanoTime();
      h.hold(stuck, start, lost::incrementAndGet);
      Heartbeater.Held busy =
          h.hold(
              leases.claim(two, "a").orElseThrow(), System.nanoTime(), busyLost::incrementAndGet);
      while (lost.get() == 0) {
        busy.committed();
        Thread.sleep(20);
      }
      long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
      assertTrue(millis >= 2_500 && millis < 5_000, millis + " ms");
      Optional<Lease> next = Optional.empty();
      while (next.isEmpty()) { // when the last heartbeat has run out
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(20).toNanos());
        busy.committed();
        Thread.sleep(20);
        next = leases.claim(two, "b");
      }
      assertEquals(stuck.unitId(), next.get().unitId());
      assertEquals(1, lost.get());
      assertEquals(0, busyLost.get());
    }
  }

  @Test
  void anIntervalThatCannotKeepTheLeaseIsRefused() {
    for (Duration bad : List.of(Duration.ZERO, Duration.ofMillis(1_600), LEASE)) {
      assertThrows(IllegalArgumentException.class, () -> new Heartbeater(leases, bad));
    }
    assertThrows(
        IllegalArgumentException.class, () -> new LeaseRepository(TestDb.DB, Duration.ZERO));
  }
}
