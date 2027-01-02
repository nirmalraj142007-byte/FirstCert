package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.detect.Detectors;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.app.pipeline.PipelineFixtures.CollectingSink;
import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.oracle.BruteForceOracle;
import firstcert.ct.CertNames;
import firstcert.ct.FileTileSource;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogEntry;
import firstcert.ct.MalformedEntryException;
import firstcert.ct.TileClient;
import firstcert.ct.TileEntryCountException;
import firstcert.ct.TileNotFoundException;
import firstcert.ct.TileSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.LongStream;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PipelineTest {
  private static final int FETCHES = 8;
  private static final int WORKERS = 2;
  private static final long MANY_TILES = 1_000_000_000L;
  private static final Duration LIMIT = Duration.ofSeconds(5);

  private final Pipeline pipeline = PipelineFixtures.pipeline(FETCHES, WORKERS);

  @Test
  void alertsOfTheFixtureTilesEqualTheOracle() {
    CollectingSink sink = new CollectingSink();
    RunStats stats = runFixtures(sink);
    assertEquals(256L * PipelineFixtures.TILES, stats.entries());
    assertEquals(0, stats.rejected());
    assertEquals(sink.alerts.size(), stats.alerts());

    Set<List<Object>> actual = new HashSet<>();
    sink.alerts.forEach(a -> actual.add(List.of(a.entryIndex(), a.name(), a.match())));
    assertEquals(sink.alerts.size(), actual.size(), "duplicate alerts");
    // APPROX would take the oracle an hour; ApproxContainmentTest compares it on a sample.
    assertTrue(actual.removeIf(a -> ((Match) a.get(2)).type() == MatchType.APPROX));
    assertEquals(oracleAlerts(), actual);
  }

  @Test
  void everyAlertHasTheScoreOfItsMatch() {
    CollectingSink sink = new CollectingSink();
    runFixtures(sink);
    Normalizer normalizer = new Normalizer();
    for (AlertCandidate a : sink.alerts) {
      NormalizedName n =
          assertInstanceOf(Normalized.class, normalizer.normalize(a.name()), a.name()).name();
      assertEquals(
          PipelineFixtures.SCORER.scores(n, List.of(a.match()))[0], a.score(), a.toString());
    }
  }

  private static Set<List<Object>> oracleAlerts() {
    BruteForceOracle oracle = new BruteForceOracle(PipelineFixtures.INDEX::isTrancoDomain);
    Normalizer normalizer = new Normalizer();
    Set<MatchType> types = Set.of(MatchType.EXACT, MatchType.TYPO);
    // A precertificate and its certificate have the same names.
    Map<NormalizedName, List<Match>> matches = new HashMap<>();
    Set<List<Object>> alerts = new HashSet<>();
    for (long t = PipelineFixtures.FROM; t < PipelineFixtures.TO; t++) {
      for (LogEntry e : tile(PipelineFixtures.TILE_FILES, t)) {
        CertNames names = CertNames.extract(e);
        Set<String> raw = new HashSet<>(names.dnsNames());
        names.commonName().ifPresent(raw::add);
        for (String s : raw) {
          if (normalizer.normalize(s) instanceof Normalized(NormalizedName n)) {
            for (Match m :
                matches.computeIfAbsent(
                    n, x -> oracle.match(x, PipelineFixtures.INDEX.watchlist(), types))) {
              alerts.add(List.of(e.index(), n.ascii(), m));
            }
          }
        }
      }
    }
    return alerts;
  }

  @Test
  void anEmptyRangeEnds() {
    RunStats stats = run(PipelineFixtures.TILE_FILES, 5, 5, new CollectingSink());
    assertEquals(0, stats.entries());
  }

  @Test
  void malformedEntriesAreCountedAndTheRestIsMatched(@TempDir Path dir) throws IOException {
    String path = TileClient.dataTilePath(0, 256);
    Path good = PipelineFixtures.ROOT.resolve(PipelineFixtures.LOG.name());
    Path file = dir.resolve(PipelineFixtures.LOG.name()).resolve(path);
    Files.createDirectories(file.getParent());
    byte[] tile =
        Files.readAllBytes(good.resolve(TileClient.dataTilePath(PipelineFixtures.FROM, 256)));

    // Break the DER of the first certificate: timestamp, type, issuer key hash (precerts), length.
    byte[] badDer = tile.clone();
    badDer[8 + 2 + (tile[9] == 1 ? 32 : 0) + 3] ^= 0x7F;
    Files.write(file, badDer);
    RunStats stats = run(new FileTileSource(dir), 0, 1, new CollectingSink());
    assertEquals(255, stats.entries());
    assertEquals(1, stats.rejected());

    // A cut tile loses everything from the cut entry on.
    Files.write(file, Arrays.copyOf(tile, tile.length / 2));
    stats = run(new FileTileSource(dir), 0, 1, new CollectingSink());
    assertTrue(stats.entries() > 0 && stats.rejected() > 1, stats.toString());
    assertEquals(256, stats.entries() + stats.rejected());
    EntryProcessor processor =
        new EntryProcessor(
            List.of(
                new Detectors.FirstCert(
                    new CertificateMatcher(PipelineFixtures.INDEX, PipelineFixtures.SCORER))),
            1,
            1);
    FetchedTile cut =
        new FetchedTile(
            "x", 0, new FileTileSource(dir).fetch(PipelineFixtures.LOG, 0, TileClient.FULL_WIDTH));
    TileResult r = processor.process(cut);
    assertEquals(cut.tile().entries().size(), r.entries());
    assertEquals(
        List.of(
            new Rejected(
                "x",
                cut.tile().entries().size(),
                256 - cut.tile().entries().size(),
                MalformedEntryException.Reason.TRUNCATED,
                r.rejected().getFirst().detail())),
        r.rejected());
    assertTrue(!r.alerts().isEmpty());
  }

  /** The saved partial tile, stored as if it were a full one: it parses, but 127 are missing. */
  @Test
  void aTileWithMissingEntriesFailsTheRun(@TempDir Path dir) throws IOException {
    Path good = PipelineFixtures.ROOT.resolve(PipelineFixtures.LOG.name());
    Path file = dir.resolve(PipelineFixtures.LOG.name()).resolve(TileClient.dataTilePath(0, 256));
    Files.createDirectories(file.getParent());
    Files.copy(good.resolve(TileClient.dataTilePath(PipelineFixtures.TO, 129)), file);
    PipelineException e = fails(() -> run(new FileTileSource(dir), 0, 1, new CollectingSink()));
    assertEquals(Reason.FETCH_FAILED, e.reason());
    TileEntryCountException cause = assertInstanceOf(TileEntryCountException.class, e.getCause());
    assertEquals(256, cause.expected());
    assertEquals(129, cause.actual());
  }

  /** The pipeline checks the total itself, whatever the source promises. */
  @Test
  void aSourceThatLosesAnEntryFailsTheRun() {
    TileSource lossy =
        (log, tile, width) -> {
          DecodedTile d = PipelineFixtures.TILE_FILES.fetch(log, tile, width);
          return new DecodedTile(d.entries().subList(1, width), d.rejected(), d.bytes());
        };
    PipelineException e =
        fails(() -> run(lossy, PipelineFixtures.FROM, PipelineFixtures.TO, new CollectingSink()));
    assertEquals(Reason.WRONG_TOTAL, e.reason());
    assertEquals(
        "WRONG_TOTAL: sycamore2027h1: 1275 entries processed, 1280 requested", e.getMessage());
  }

  /** A permit is held until its tile is queued, so a blocked sink stops the downloads. */
  @Test
  void aBlockedSinkStopsTheFetches() throws InterruptedException {
    AtomicInteger fetches = new AtomicInteger();
    TileSource counting =
        (log, tile, width) -> {
          fetches.incrementAndGet();
          return PipelineFixtures.ENDLESS.fetch(log, tile, width);
        };
    CountDownLatch release = new CountDownLatch(1);
    CollectingSink collected = new CollectingSink();
    AtomicLong entries = new AtomicLong();
    int tiles = 200;
    AlertSink blocked =
        batch -> {
          await(release);
          collected.accept(batch);
        };
    Thread runner =
        Thread.ofPlatform()
            .daemon()
            .start(() -> entries.set(run(counting, 0, tiles, blocked).entries()));
    int most = Pipeline.QUEUE_TILES + FETCHES + WORKERS;
    awaitTrue(() -> fetches.get() >= most);
    Thread.sleep(300);
    assertEquals(most, fetches.get());
    assertEquals(Pipeline.QUEUE_TILES, pipeline.maxQueueSize());

    release.countDown();
    runner.join(Duration.ofSeconds(60));
    assertEquals(256L * tiles, entries.get());
    assertEquals(tiles, fetches.get());
    assertEquals(Pipeline.QUEUE_TILES, pipeline.maxQueueSize());
  }

  /** As the units of one worker do. */
  @Test
  void severalRunsShareTheFetchesTheRoomAndTheThreads() throws InterruptedException {
    AtomicInteger fetches = new AtomicInteger();
    AtomicInteger inFetch = new AtomicInteger();
    AtomicInteger mostInFetch = new AtomicInteger();
    TileSource counting =
        (log, tile, width) -> {
          fetches.incrementAndGet();
          mostInFetch.accumulateAndGet(inFetch.incrementAndGet(), Math::max);
          try {
            return PipelineFixtures.ENDLESS.fetch(log, tile, width);
          } finally {
            inFetch.decrementAndGet();
          }
        };
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger inSink = new AtomicInteger();
    AtomicInteger mostInSink = new AtomicInteger();
    AlertSink blocked =
        batch -> {
          mostInSink.accumulateAndGet(inSink.incrementAndGet(), Math::max);
          await(release);
          inSink.decrementAndGet();
        };
    AtomicLong entries = new AtomicLong();
    List<Thread> runs = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      runs.add(
          Thread.ofPlatform()
              .daemon()
              .start(() -> entries.addAndGet(run(counting, 0, 60, blocked).entries())));
    }
    int most = Pipeline.QUEUE_TILES + FETCHES + WORKERS;
    awaitTrue(() -> fetches.get() >= most);
    Thread.sleep(300);
    assertEquals(most, fetches.get());
    assertEquals(Pipeline.QUEUE_TILES, pipeline.maxQueueSize());
    assertEquals(WORKERS, inSink.get());

    release.countDown();
    for (Thread t : runs) {
      assertTrue(t.join(Duration.ofSeconds(60)));
    }
    assertEquals(256L * 4 * 60, entries.get());
    assertTrue(mostInFetch.get() <= FETCHES, mostInFetch + " fetches at once");
    assertEquals(WORKERS, mostInSink.get());
    assertEquals(Pipeline.QUEUE_TILES, pipeline.maxQueueSize());
    assertEquals(FETCHES, pipeline.freePermits(PipelineFixtures.LOG));
  }

  /** One run is stopped while it fills the shared room; the other one must not notice. */
  @Test
  void aStoppedRunLeavesNothingBehindForTheOthers() {
    CompletableFuture<Void> stop = new CompletableFuture<>();
    CountDownLatch never = new CountDownLatch(1);
    CompletableFuture<PipelineException> stopped =
        CompletableFuture.supplyAsync(() ->
            fails(() ->
                pipeline.run(
                    PipelineFixtures.ENDLESS,
                    PipelineFixtures.LOG,
                    0,
                    MANY_TILES,
                    batch -> await(never),
                    stop,
                    () -> false)));
    awaitTrue(() -> pipeline.maxQueueSize() == Pipeline.QUEUE_TILES);
    CompletableFuture<RunStats> other =
        CompletableFuture.supplyAsync(
            () -> run(PipelineFixtures.ENDLESS, 0, 100, new CollectingSink()));
    stop.complete(null);
    assertEquals(Reason.STOPPED, stopped.join().reason());
    assertEquals(256L * 100, other.join().entries());
    assertUsableAgain();
  }

  /** Every tile that was started is delivered, without a gap. */
  @Test
  void aDrainedRunEndsNormallyWithTheTilesInWork() {
    AtomicBoolean draining = new AtomicBoolean();
    ConcurrentLinkedQueue<Long> tiles = new ConcurrentLinkedQueue<>();
    AlertSink sink =
        batch -> {
          tiles.add(batch.tileIndex());
          if (tiles.size() == 20) {
            draining.set(true);
          }
        };
    RunStats stats =
        pipeline.run(
            PipelineFixtures.ENDLESS,
            PipelineFixtures.LOG,
            0,
            MANY_TILES,
            sink,
            new CompletableFuture<>(),
            draining::get);
    assertTrue(tiles.size() >= 20 && tiles.size() < 200, tiles.size() + " tiles");
    assertEquals(256L * tiles.size(), stats.entries());
    assertEquals(
        LongStream.range(0, tiles.size()).boxed().toList(), tiles.stream().sorted().toList());
    assertUsableAgain();
  }

  @RepeatedTest(5)
  void aFailingTileStopsTheRunWhileTheQueueIsFull() {
    AtomicLong failedAt = new AtomicLong();
    CountDownLatch never = new CountDownLatch(1);
    PipelineException e =
        fails(() -> run(failingOnceTheQueueIsFull(failedAt), 0, MANY_TILES, batch -> await(never)));
    assertStoppedSince(failedAt.get());
    assertEquals(Reason.FETCH_FAILED, e.reason());
    assertInstanceOf(TileNotFoundException.class, e.getCause());
    assertUsableAgain();
  }

  @RepeatedTest(5)
  void aFailingSinkStopsTheRunWhileTheQueueIsFull() {
    AtomicLong failedAt = new AtomicLong();
    IllegalStateException broken = new IllegalStateException("disk full");
    AlertSink sink =
        batch -> {
          awaitTrue(() -> pipeline.maxQueueSize() == Pipeline.QUEUE_TILES);
          failedAt.compareAndSet(0, System.nanoTime());
          throw broken;
        };
    PipelineException e = fails(() -> run(PipelineFixtures.ENDLESS, 0, MANY_TILES, sink));
    assertStoppedSince(failedAt.get());
    assertEquals(Reason.SINK_FAILED, e.reason());
    assertSame(broken, e.getCause());
    assertUsableAgain();
  }

  /** The failure is the last thing that happens: no other thread is left to notice it. */
  @Test
  void aSinkFailingOnTheLastTileIsNotASuccess() {
    AtomicInteger batches = new AtomicInteger();
    AlertSink sink =
        batch -> {
          if (batches.incrementAndGet() == PipelineFixtures.TILES) {
            throw new AssertionError("an Error, not an Exception");
          }
        };
    PipelineException e = fails(() -> runFixtures(sink));
    assertEquals(Reason.SINK_FAILED, e.reason());
    assertInstanceOf(AssertionError.class, e.getCause());
  }

  /** The end of the run is where a sink writes what it still holds. */
  @Test
  void aSinkFailingAtTheEndIsNotASuccess() {
    IllegalStateException broken = new IllegalStateException("disk full");
    AlertSink sink =
        new AlertSink() {
          @Override
          public void accept(TileResult tile) {}

          @Override
          public void finish() {
            throw broken;
          }
        };
    PipelineException e = fails(() -> runFixtures(sink));
    assertEquals(Reason.SINK_FAILED, e.reason());
    assertSame(broken, e.getCause());
  }

  @Test
  void theSinkGetsEveryTileAlsoWithoutAlerts() {
    TileSource empty =
        (log, tile, width) ->
            new DecodedTile(
                List.of(),
                List.of(
                    new LeafDecoder.Rejected(
                        MalformedEntryException.Reason.TRUNCATED, 7, tile * width, width)),
                0);
    ConcurrentLinkedQueue<TileResult> tiles = new ConcurrentLinkedQueue<>();
    run(empty, 3, 5, tiles::add);
    Rejected first =
        new Rejected(
            "sycamore2027h1", 768, 256, MalformedEntryException.Reason.TRUNCATED, "at byte 7");
    assertEquals(List.of(3L, 4L), tiles.stream().map(TileResult::tileIndex).sorted().toList());
    assertTrue(tiles.stream().anyMatch(t -> t.rejected().equals(List.of(first))));
  }

  @Test
  void aSinkThatIgnoresInterruptsCannotHoldUpTheReport() {
    AtomicLong failedAt = new AtomicLong();
    AtomicBoolean release = new AtomicBoolean();
    AtomicInteger batches = new AtomicInteger();
    AlertSink stubborn =
        batch -> {
          batches.incrementAndGet();
          swallowInterruptsUntil(release);
        };
    TileSource failing = failingOnceTheQueueIsFull(failedAt);
    TileSource source =
        (log, tile, width) -> {
          if (tile == 10) {
            // A full queue alone does not mean that every worker has delivered its first tile.
            awaitTrue(() -> batches.get() == WORKERS);
          }
          return failing.fetch(log, tile, width);
        };
    try {
      PipelineException e = fails(() -> run(source, 0, MANY_TILES, stubborn));
      assertTrue(System.nanoTime() - failedAt.get() < LIMIT.toNanos());
      assertEquals(Reason.FETCH_FAILED, e.reason());
    } finally {
      release.set(true);
    }
    awaitTrue(() -> workerThreads() == 0);
    awaitTrue(() -> pipeline.freePermits(PipelineFixtures.LOG) == FETCHES);
    assertEquals(WORKERS, batches.get(), "a stopped run must not go on delivering alerts");
  }

  private static void swallowInterruptsUntil(AtomicBoolean release) {
    while (!release.get()) {
      LockSupport.parkNanos(1_000_000);
      boolean ignored = Thread.interrupted();
    }
  }

  @Test
  void interruptionStopsEveryThread() throws InterruptedException {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    AtomicBoolean flag = new AtomicBoolean();
    CountDownLatch never = new CountDownLatch(1);
    Thread runner =
        Thread.ofPlatform()
            .daemon()
            .start(() -> {
              try {
                run(PipelineFixtures.ENDLESS, 0, MANY_TILES, batch -> await(never));
              } catch (PipelineException e) {
                thrown.set(e);
                flag.set(Thread.currentThread().isInterrupted());
              }
            });
    awaitTrue(() -> pipeline.maxQueueSize() == Pipeline.QUEUE_TILES);
    final long at = System.nanoTime();
    runner.interrupt();
    runner.join(LIMIT);
    assertStoppedSince(at);
    assertEquals(
        Reason.INTERRUPTED, assertInstanceOf(PipelineException.class, thrown.get()).reason());
    assertTrue(flag.get(), "the interrupt flag must be set again");
    assertUsableAgain();
  }

  @Test
  void alertsCarryTheDataOfTheirEntry() {
    CollectingSink sink = new CollectingSink();
    runFixtures(sink);
    AlertCandidate a = sink.alerts.element();
    LogEntry e =
        tile(PipelineFixtures.TILE_FILES, a.entryIndex() / 256).get((int) (a.entryIndex() % 256));
    assertEquals(e.index(), a.entryIndex());
    assertArrayEquals(e.leafHash(), a.leafHash());
    assertEquals(e.timestampMillis(), a.ctTimeMillis());
    assertEquals("sycamore2027h1", a.log());
  }

  /** Tile 10 does not exist, which shows only once the queue is full. */
  private TileSource failingOnceTheQueueIsFull(AtomicLong failedAt) {
    return (log, tile, width) -> {
      if (tile != 10) {
        return PipelineFixtures.ENDLESS.fetch(log, tile, width);
      }
      awaitTrue(() -> pipeline.maxQueueSize() == Pipeline.QUEUE_TILES);
      failedAt.set(System.nanoTime());
      return PipelineFixtures.TILE_FILES.fetch(log, tile, width);
    };
  }

  private RunStats runFixtures(AlertSink sink) {
    return run(PipelineFixtures.TILE_FILES, PipelineFixtures.FROM, PipelineFixtures.TO, sink);
  }

  private RunStats run(TileSource src, long from, long to, AlertSink sink) {
    return pipeline.run(src, PipelineFixtures.LOG, from, to, sink);
  }

  private static PipelineException fails(Runnable run) {
    return assertTimeoutPreemptively(
        Duration.ofSeconds(30), () -> assertThrows(PipelineException.class, run::run));
  }

  private static void assertStoppedSince(long nanoTime) {
    Duration took = Duration.ofNanos(System.nanoTime() - nanoTime);
    assertTrue(took.compareTo(LIMIT) < 0, "took " + took);
    // A pool reports termination from its last thread, which may still be on its way out.
    awaitTrue(() -> workerThreads() == 0);
  }

  /** All permits must be back: a run with fewer permits than fetches would still work, slowly. */
  private void assertUsableAgain() {
    assertEquals(FETCHES, pipeline.freePermits(PipelineFixtures.LOG));
    assertEquals(256L * PipelineFixtures.TILES, runFixtures(new CollectingSink()).entries());
  }

  private static long workerThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(t -> t.getName().startsWith("fc-match-"))
        .count();
  }

  private static List<LogEntry> tile(TileSource src, long tile) {
    return src.fetch(PipelineFixtures.LOG, tile, TileClient.FULL_WIDTH).entries();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    }
  }

  private static void awaitTrue(BooleanSupplier condition) {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not reached");
      }
      LockSupport.parkNanos(1_000_000);
    }
  }
}
