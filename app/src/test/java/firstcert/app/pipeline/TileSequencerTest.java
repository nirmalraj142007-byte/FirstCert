package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class TileSequencerTest {
  private static final int GROUP = 4;

  private final List<List<Long>> commits = Collections.synchronizedList(new ArrayList<>());

  private void commit(List<TileResult> group) {
    commits.add(group.stream().map(TileResult::tileIndex).toList());
  }

  @Test
  void commitsFullGroupsInOrderAndTheRestAtTheEnd() {
    TileSequencer s = new TileSequencer(10, 16, 8, GROUP, this::commit);
    for (long t : new long[] {11, 13, 12, 14}) {
      s.add(tile(t));
    }
    assertEquals(List.of(), commits, "tile 10 is missing");
    s.add(tile(10));
    assertEquals(List.of(List.of(10L, 11L, 12L, 13L)), commits);
    s.add(tile(15)); // the last one, so its group need not be full
    assertEquals(List.of(List.of(10L, 11L, 12L, 13L), List.of(14L, 15L)), commits);
    s.finish();
    assertEquals(List.of(List.of(10L, 11L, 12L, 13L), List.of(14L, 15L)), commits);
  }

  @Test
  void aGapAtTheEndIsAnError() {
    TileSequencer s = new TileSequencer(0, 8, 8, GROUP, this::commit);
    s.add(tile(0));
    s.add(tile(2));
    assertThrows(IllegalStateException.class, s::finish);
    assertEquals(List.of(), commits);
  }

  /** A drained run ends with fewer tiles than a group; the end of the range is not reached. */
  @Test
  void finishCommitsWhatIsLeftWithoutAGap() {
    TileSequencer s = new TileSequencer(0, 40, 8, GROUP, this::commit);
    LongStream.range(0, 6).forEach(t -> s.add(tile(t)));
    assertEquals(List.of(List.of(0L, 1L, 2L, 3L)), commits);
    s.finish();
    assertEquals(List.of(List.of(0L, 1L, 2L, 3L), List.of(4L, 5L)), commits);
    s.finish();
    assertEquals(2, commits.size());
  }

  @Test
  void refusesTilesTwiceAndOutsideTheWindow() {
    TileSequencer s = new TileSequencer(5, 40, 8, GROUP, this::commit);
    s.add(tile(6));
    assertThrows(IllegalStateException.class, () -> s.add(tile(6)));
    assertThrows(IllegalStateException.class, () -> s.add(tile(4)));
    assertThrows(IllegalStateException.class, () -> s.add(tile(13)));
    assertThrows(
        IllegalArgumentException.class, () -> new TileSequencer(0, 8, 3, GROUP, this::commit));
  }

  @Test
  void nothingIsCommittedAfterAFailure() {
    AtomicInteger calls = new AtomicInteger();
    TileSequencer s =
        new TileSequencer(
            0,
            40,
            16,
            GROUP,
            group -> {
              calls.incrementAndGet();
              throw new IllegalStateException("broken");
            });
    LongStream.range(0, 3).forEach(t -> s.add(tile(t)));
    assertThrows(IllegalStateException.class, () -> s.add(tile(3)));
    LongStream.range(4, 12).forEach(t -> s.add(tile(t)));
    assertThrows(IllegalStateException.class, s::finish);
    assertEquals(1, calls.get());
  }

  /** While one thread commits, the others only leave their tiles behind. */
  @Test
  void aSlowCommitDoesNotHoldUpTheOtherThreads() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    TileSequencer s =
        new TileSequencer(
            0,
            40,
            16,
            GROUP,
            group -> {
              commit(group);
              started.countDown();
              awaitQuietly(release);
            });
    LongStream.range(0, 3).forEach(t -> s.add(tile(t)));
    Thread committer = Thread.ofPlatform().daemon().start(() -> s.add(tile(3)));
    started.await();
    LongStream.range(4, 8).forEach(t -> s.add(tile(t)));
    assertEquals(1, commits.size());
    release.countDown();
    committer.join(Duration.ofSeconds(10));
    assertEquals(List.of(List.of(0L, 1L, 2L, 3L), List.of(4L, 5L, 6L, 7L)), commits);
  }

  @Test
  void reserveWaitsForTheWindowToMove() throws Exception {
    TileSequencer s = new TileSequencer(0, 40, GROUP, GROUP, this::commit);
    s.reserve(3);
    Thread waiting =
        Thread.ofPlatform().daemon().start(() -> assertDoesNotThrow(() -> s.reserve(4)));
    LongStream.range(0, 3).forEach(t -> s.add(tile(t)));
    assertFalse(waiting.join(Duration.ofMillis(100)));
    s.add(tile(3));
    assertTrue(waiting.join(Duration.ofSeconds(10)));
  }

  @Property
  void anyOrderGivesTheSameCommits(
      @ForAll @IntRange(min = 0, max = 40) int count, @ForAll Random random) {
    List<List<Long>> got = new ArrayList<>();
    TileSequencer s =
        new TileSequencer(
            7,
            7 + count,
            40,
            GROUP,
            group -> got.add(group.stream().map(TileResult::tileIndex).toList()));
    List<Long> order = new ArrayList<>(LongStream.range(7, 7 + count).boxed().toList());
    Collections.shuffle(order, random);
    order.forEach(t -> s.add(tile(t)));
    s.finish();
    assertEquals(
        LongStream.range(7, 7 + count).boxed().toList(),
        got.stream().flatMap(List::stream).toList());
    assertEquals((count + GROUP - 1) / GROUP, got.size());
  }

  /** The window is small, so threads constantly wait for each other. */
  @Tag("stress")
  @Test
  void manyThreadsNeverLoseOrReorderATile() throws Exception {
    int threads = 8;
    for (int round = 0; round < 50; round++) {
      long count = 2_000L + round;
      ConcurrentLinkedQueue<Long> committed = new ConcurrentLinkedQueue<>();
      AtomicInteger inCommit = new AtomicInteger();
      TileSequencer s =
          new TileSequencer(
              0,
              count,
              threads + GROUP,
              GROUP,
              group -> {
                assertEquals(1, inCommit.incrementAndGet());
                group.forEach(t -> committed.add(t.tileIndex()));
                inCommit.decrementAndGet();
              });
      try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
        List<Future<?>> running = new ArrayList<>();
        for (long t = 0; t < count; t++) {
          long tile = t;
          s.reserve(tile);
          running.add(pool.submit(() -> s.add(tile(tile))));
        }
        for (Future<?> f : running) {
          f.get();
        }
      }
      s.finish();
      assertEquals(LongStream.range(0, count).boxed().toList(), List.copyOf(committed));
    }
  }

  private static TileResult tile(long index) {
    return new TileResult("log", index, 256, List.of(), List.of(), 0, null);
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
