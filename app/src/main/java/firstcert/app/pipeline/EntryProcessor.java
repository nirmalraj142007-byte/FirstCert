package firstcert.app.pipeline;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import firstcert.app.detect.Detectors.Detector;
import firstcert.app.detect.Detectors.EntryContext;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.core.normalize.Normalizer;
import firstcert.ct.CertNames;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LogEntry;
import firstcert.ct.MalformedEntryException;
import firstcert.ct.MerkleTree;
import firstcert.ct.TileClient;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Parses and matches tiles on a fixed number of platform threads, which all runs of a pipeline
 * share, as they share the room for tiles that wait for a thread. First come, first served.
 *
 * <p>Platform threads, because matching never blocks and would keep virtual threads from running,
 * and because the interrupt that stops a run would close the database connection of a virtual
 * thread in the middle of a commit.
 */
final class EntryProcessor {
  private static final Logger LOG = LoggerFactory.getLogger(EntryProcessor.class);

  /** As in the issuer of its certificates; what phishing_catcher compares with. */
  private static final Optional<String> LETS_ENCRYPT = Optional.of("Let's Encrypt");

  private final List<Detector> detectors;
  private final Normalizer normalizer = new Normalizer();
  private final int roomTiles;
  private final Semaphore room;
  private final LongAccumulator maxWaiting = new LongAccumulator(Math::max, 0);
  private final ThreadPoolExecutor threads;

  /**
   * @param threadCount matching threads; they end when there is nothing to do for a second
   * @param roomTiles tiles that may wait for a thread
   */
  EntryProcessor(List<Detector> detectors, int threadCount, int roomTiles) {
    this.detectors = List.copyOf(detectors);
    this.roomTiles = roomTiles;
    this.room = new Semaphore(roomTiles, true);
    // Daemons: a thread stuck in a sink must not keep the process alive after the run failed.
    this.threads =
        new ThreadPoolExecutor(
            threadCount,
            threadCount,
            1,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), // never longer than roomTiles
            Thread.ofPlatform().daemon().name("fc-match-", 0).factory());
    threads.allowCoreThreadTimeOut(true);
  }

  /** The most tiles that have waited at once, over all runs. */
  long maxWaiting() {
    return maxWaiting.get();
  }

  /** The tiles of one run. */
  final class Run {
    private final AlertSink sink;

    /** The logging context of the thread that started the run. */
    private final @Nullable Map<String, String> mdc = MDC.getCopyOfContextMap();

    /** Fetchers that have not ended, plus tiles without a result. */
    private final AtomicLong open;

    /** Keeps only its first completion, so failures caused by stopping do not hide the real one. */
    private final CompletableFuture<Void> outcome = new CompletableFuture<>();

    /** The matching threads that work for this run now. */
    @GuardedBy("this")
    private final Set<Thread> working = new HashSet<>();

    @GuardedBy("this")
    private boolean stopped;

    final LongAdder entries = new LongAdder();
    final LongAdder rejected = new LongAdder();
    final LongAdder rejectedNames = new LongAdder();
    final LongAdder alerts = new LongAdder();
    final LongAdder bytes = new LongAdder();

    /**
     * @param fetchers how many will call {@link #fetcherDone}, at least one
     */
    Run(AlertSink sink, int fetchers) {
      this.sink = sink;
      this.open = new AtomicLong(fetchers);
    }

    /** Hands over a tile, once there is room for it. */
    void submit(FetchedTile t) throws InterruptedException {
      room.acquire();
      maxWaiting.accumulate(roomTiles - room.availablePermits());
      open.incrementAndGet();
      threads.execute(() -> work(t));
    }

    void fetcherDone() {
      oneDone();
    }

    private void oneDone() {
      if (open.decrementAndGet() == 0) {
        outcome.complete(null);
      }
    }

    /** Lets {@link #await} throw this, if it is the first failure. */
    void fail(PipelineException e) {
      outcome.completeExceptionally(e);
    }

    /** Waits until every fetcher has ended and the sink has taken the result of every tile. */
    void await() throws InterruptedException {
      try {
        outcome.get();
      } catch (ExecutionException e) {
        if (e.getCause() instanceof PipelineException failure) {
          throw failure;
        }
        throw new IllegalStateException("only PipelineExceptions are reported", e);
      }
    }

    private void work(FetchedTile t) {
      room.release();
      if (!enter()) {
        return;
      }
      if (mdc != null) {
        MDC.setContextMap(mdc);
      }
      try {
        handle(t);
      } catch (PipelineException e) {
        fail(e);
        return;
      } catch (Throwable e) {
        fail(new PipelineException(Reason.PROCESSING_FAILED, "worker failed", e));
        return;
      } finally {
        MDC.clear();
        leave();
      }
      oneDone();
    }

    private synchronized boolean enter() {
      return !stopped && working.add(Thread.currentThread());
    }

    private synchronized void leave() {
      working.remove(Thread.currentThread());
      boolean _ = Thread.interrupted(); // meant for this run, not for the next one
      notifyAll();
    }

    synchronized boolean isStopped() {
      return stopped;
    }

    /** Interrupts the threads that work for this run, and drops its waiting tiles. */
    synchronized void stop() {
      stopped = true;
      working.forEach(Thread::interrupt);
    }

    /**
     * Waits until no thread works for this run any more, but not for ever: a sink may ignore the
     * interrupt.
     *
     * @return false if some still do
     */
    synchronized boolean awaitIdle(long millis) {
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
      boolean interrupted = Thread.interrupted();
      try {
        while (!working.isEmpty()) {
          long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
          if (left <= 0) {
            return false;
          }
          try {
            wait(left);
          } catch (InterruptedException e) {
            interrupted = true;
          }
        }
        return true;
      } finally {
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }

    private void handle(FetchedTile t) {
      TileResult r = process(t);
      if (!r.rejected().isEmpty()) {
        LOG.warn("tile {} of {}: rejected {}", t.tileIndex(), t.log(), r.rejected());
      }
      try {
        sink.accept(r);
      } catch (Throwable e) {
        throw new PipelineException(
            Reason.SINK_FAILED, "result of tile " + t.tileIndex() + " of " + t.log(), e);
      }
      entries.add(r.entries());
      rejected.add(r.rejectedEntries());
      rejectedNames.add(r.rejectedNames());
      alerts.add(r.alerts().size());
      bytes.add(t.tile().bytes());
    }
  }

  /** Matches every name of every entry. Malformed entries are returned, not thrown. */
  TileResult process(FetchedTile t) {
    List<AlertCandidate> alerts = new ArrayList<>();
    List<Rejected> rejected = new ArrayList<>();
    int entries = 0;
    int rejectedNames = 0;
    LeafHashes leaves = new LeafHashes(t.tileIndex());
    for (LeafDecoder.Rejected r : t.tile().rejected()) {
      rejected.add(
          new Rejected(t.log(), r.index(), r.count(), r.reason(), "at byte " + r.offset()));
    }
    for (LogEntry e : t.tile().entries()) {
      leaves.add(e);
      CertNames names;
      try {
        names = CertNames.extract(e);
      } catch (MalformedEntryException ex) {
        rejected.add(
            new Rejected(t.log(), e.index(), 1, ex.reason(), String.valueOf(ex.getMessage())));
        continue;
      }
      entries++;
      List<String> raw = new ArrayList<>(names.dnsNames());
      names.commonName().ifPresent(raw::add);
      CertificateMatcher.Different different = CertificateMatcher.different(normalizer, raw);
      rejectedNames += different.rejected();
      EntryContext context =
          new EntryContext(
              t.log(),
              e.index(),
              e.leafHash(),
              e.timestampMillis(),
              different.names(),
              names.issuerOrganization().equals(LETS_ENCRYPT));
      for (Detector d : detectors) {
        alerts.addAll(d.evaluate(context));
      }
    }
    return new TileResult(
        t.log(), t.tileIndex(), entries, alerts, rejected, rejectedNames, leaves.root());
  }

  /** The leaf hashes of the entries of one tile as they are processed. */
  private static final class LeafHashes {
    private final long firstIndex;
    private final byte[] hashes = new byte[TileClient.FULL_WIDTH * MerkleTree.HASH_BYTES];
    private final BitSet added = new BitSet(TileClient.FULL_WIDTH);

    LeafHashes(long tile) {
      this.firstIndex = tile * TileClient.FULL_WIDTH;
    }

    void add(LogEntry e) {
      long inTile = e.index() - firstIndex;
      if (inTile < 0 || inTile >= TileClient.FULL_WIDTH) {
        throw new IllegalStateException(
            "entry " + e.index() + " is not in the tile from " + firstIndex + " on");
      }
      int i = (int) inTile;
      System.arraycopy(e.leafHash(), 0, hashes, i * MerkleTree.HASH_BYTES, MerkleTree.HASH_BYTES);
      added.set(i);
    }

    /** Null if an entry of the tile is missing. */
    byte @Nullable [] root() {
      return added.cardinality() == TileClient.FULL_WIDTH ? MerkleTree.tileRoot(hashes) : null;
    }
  }
}
