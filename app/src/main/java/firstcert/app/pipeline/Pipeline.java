package firstcert.app.pipeline;

import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.stream.LongStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads tiles, matches their certificate names and hands the results to a sink:
 *
 * <pre>
 * virtual fetch threads -> queue of 64 tiles -> one worker thread per core -> sink
 * </pre>
 *
 * <p>Each step blocks when the next one is slow. The first failure of any thread stops the run.
 * Thread-safe; runs on the same log share its fetch limit.
 */
public final class Pipeline {
  static final int QUEUE_TILES = 64;

  /** How long a stopped run waits for its threads; keeps the report of a failure under 5 s. */
  private static final long STOP_MILLIS = 3_000;

  private static final Logger LOG = LoggerFactory.getLogger(Pipeline.class);

  private final NameScorer scorer;
  private final CertificateMatcher matcher;
  private final int maxFetchPerLog;
  private final int threads;
  private final Map<String, Semaphore> permits = new ConcurrentHashMap<>();
  private final LongAccumulator maxQueueSize = new LongAccumulator(Math::max, 0);

  /**
   * @param scorer made for the watchlist of the index
   * @param maxFetchPerLog tiles of one log that are fetched at the same time
   * @param threads parsing and matching threads, normally one per core
   */
  public Pipeline(BrandIndex index, NameScorer scorer, int maxFetchPerLog, int threads) {
    if (maxFetchPerLog < 1 || threads < 1) {
      throw new IllegalArgumentException("maxFetchPerLog and threads must be at least 1");
    }
    this.scorer = scorer;
    this.matcher = new CertificateMatcher(index, scorer);
    this.maxFetchPerLog = maxFetchPerLog;
    this.threads = threads;
  }

  /**
   * Processes the full tiles {@code fromTile} (inclusive) to {@code toTile} (exclusive). Returns
   * only after every requested entry was matched or rejected and the sink took every result.
   *
   * @throws PipelineException if anything failed or this thread was interrupted; the sink may have
   *     received some of the results by then
   */
  public RunStats run(TileSource src, LogInfo log, long fromTile, long toTile, AlertSink sink) {
    return run(src, log, fromTile, toTile, sink, new CompletableFuture<>());
  }

  /**
   * Like {@link #run(TileSource, LogInfo, long, long, AlertSink)}, and stops when told to.
   *
   * @param stop completing it ends the run with {@link Reason#STOPPED}
   */
  public RunStats run(
      TileSource src,
      LogInfo log,
      long fromTile,
      long toTile,
      AlertSink sink,
      CompletableFuture<Void> stop) {
    if (fromTile < 0 || toTile < fromTile) {
      throw new IllegalArgumentException("bad tile range " + fromTile + " to " + toTile);
    }
    final long start = System.nanoTime();
    BlockingQueue<FetchedTile> queue = new ArrayBlockingQueue<>(QUEUE_TILES);
    // Keeps only its first completion, so failures caused by stopping do not hide the real one.
    CompletableFuture<Void> outcome = new CompletableFuture<>();
    CompletableFuture<Boolean> stopping =
        stop.thenApply(v ->
            outcome.completeExceptionally(
                new PipelineException(Reason.STOPPED, "run on " + log.name(), null)));
    EntryProcessor processor =
        new EntryProcessor(
            matcher,
            threads,
            queue,
            sink,
            () -> outcome.complete(null),
            outcome::completeExceptionally);
    TileFetcher fetcher =
        new TileFetcher(
            src, log, permits(log), sink, queue, maxQueueSize, outcome::completeExceptionally);
    try {
      processor.start();
      fetcher.start(LongStream.range(fromTile, toTile), threads);
      outcome.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PipelineException(Reason.INTERRUPTED, "run on " + log.name(), e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof PipelineException failure) {
        throw failure;
      }
      throw new IllegalStateException("only PipelineExceptions are reported", e);
    } finally {
      stopping.cancel(false);
      awaitStop(fetcher.stop(), processor.stop());
    }
    long requested = (toTile - fromTile) * TileClient.FULL_WIDTH;
    long total = processor.entries.sum() + processor.rejected.sum();
    if (total != requested) {
      throw new PipelineException(
          Reason.WRONG_TOTAL,
          log.name() + ": " + total + " entries processed, " + requested + " requested",
          null);
    }
    try {
      sink.finish();
    } catch (Throwable e) {
      throw new PipelineException(Reason.SINK_FAILED, "end of run on " + log.name(), e);
    }
    if (processor.rejectedNames.sum() > 0) {
      LOG.info("{}: {} names cannot be matched", log.name(), processor.rejectedNames.sum());
    }
    return new RunStats(
        processor.entries.sum(),
        processor.rejected.sum(),
        processor.alerts.sum(),
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
  }

  /** Alerts with a lower score are not worth storing. */
  double scoreFloor() {
    return scorer.scoreFloor();
  }

  /** Waits for the threads, but not forever: a sink or source may ignore the interrupt. */
  private static void awaitStop(ExecutorService... executors) {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_MILLIS);
    boolean interrupted = Thread.interrupted();
    try {
      for (ExecutorService e : executors) {
        if (!e.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
          LOG.warn("threads of a stopped run did not end within {} ms", STOP_MILLIS);
          return;
        }
      }
    } catch (InterruptedException e) {
      interrupted = true;
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Fetches of this log that could start now. */
  int freePermits(LogInfo log) {
    return permits(log).availablePermits();
  }

  private Semaphore permits(LogInfo log) {
    return permits.computeIfAbsent(log.name(), name -> new Semaphore(maxFetchPerLog));
  }

  /** The most tiles that were in the queue at once, over all runs. */
  long maxQueueSize() {
    return maxQueueSize.get();
  }
}
