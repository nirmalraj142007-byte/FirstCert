package firstcert.app.pipeline;

import firstcert.app.coord.UnitScope;
import firstcert.app.detect.Detectors;
import firstcert.app.detect.Detectors.Detector;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Reads tiles, matches their certificate names and hands the results to a sink:
 *
 * <pre>
 * virtual fetch threads -> room for 64 tiles -> one matching thread per core -> sink
 * </pre>
 *
 * <p>Each step blocks when the next one is slow. The first failure of any thread stops the run.
 *
 * <p>Thread-safe. Several runs at once share all limits: the fetches of a log, the room and the
 * matching threads are totals of this object, however many runs there are.
 */
public final class Pipeline {
  static final int QUEUE_TILES = 64;

  /** How long a stopped run waits for matching threads; a sink may ignore the interrupt. */
  private static final long STOP_MILLIS = 3_000;

  private static final Logger LOG = LoggerFactory.getLogger(Pipeline.class);

  private final List<Detector> detectors;
  private final EntryProcessor processor;
  private final int maxFetchPerLog;
  private final UnitScope.Kind scopes;
  private final Map<String, Semaphore> permits = new ConcurrentHashMap<>();

  /**
   * With every match of the index.
   *
   * @param scorer made for the watchlist of the index
   * @param maxFetchPerLog tiles of one log that are fetched at the same time
   * @param threads parsing and matching threads, normally one per core
   * @param scopes what the fetching threads of a run live in
   */
  public Pipeline(
      BrandIndex index, NameScorer scorer, int maxFetchPerLog, int threads, UnitScope.Kind scopes) {
    this(new CertificateMatcher(index, scorer), maxFetchPerLog, threads, scopes);
  }

  /** Like the other constructor, for a matcher of any kind. */
  public Pipeline(
      CertificateMatcher matcher, int maxFetchPerLog, int threads, UnitScope.Kind scopes) {
    this(List.of(new Detectors.FirstCert(matcher)), maxFetchPerLog, threads, scopes);
  }

  /** With several detectors, which all see the same names. */
  public Pipeline(
      List<Detector> detectors, int maxFetchPerLog, int threads, UnitScope.Kind scopes) {
    if (maxFetchPerLog < 1 || threads < 1) {
      throw new IllegalArgumentException("maxFetchPerLog and threads must be at least 1");
    }
    this.detectors = List.copyOf(detectors);
    this.processor = new EntryProcessor(detectors, threads, QUEUE_TILES);
    this.maxFetchPerLog = maxFetchPerLog;
    this.scopes = scopes;
  }

  /**
   * Processes the full tiles {@code fromTile} (inclusive) to {@code toTile} (exclusive). Returns
   * only after every requested entry was matched or rejected and the sink took every result.
   *
   * @throws PipelineException if anything failed or this thread was interrupted; the sink may have
   *     received some of the results by then
   */
  public RunStats run(TileSource src, LogInfo log, long fromTile, long toTile, AlertSink sink) {
    return run(src, log, fromTile, toTile, sink, new CompletableFuture<>(), () -> false);
  }

  /**
   * Like {@link #run(TileSource, LogInfo, long, long, AlertSink)}, and ends early when told to.
   *
   * @param stop completing it ends the run at once, with {@link Reason#STOPPED}
   * @param draining when it becomes true, no further tile is started, and the run ends normally
   *     when the started ones are done; its totals then show that tiles are missing at the end
   */
  public RunStats run(
      TileSource src,
      LogInfo log,
      long fromTile,
      long toTile,
      AlertSink sink,
      CompletableFuture<Void> stop,
      BooleanSupplier draining) {
    if (fromTile < 0 || toTile < fromTile) {
      throw new IllegalArgumentException("bad tile range " + fromTile + " to " + toTile);
    }
    final long start = System.nanoTime();
    int fetchers = (int) Math.max(1, Math.min(maxFetchPerLog, toTile - fromTile));
    EntryProcessor.Run matching = processor.new Run(sink, fetchers);
    TileFetcher fetcher =
        new TileFetcher(src, log, fromTile, toTile, permits(log), sink, matching, draining);
    // A scope can only be ended from another thread by a task that fails: matching::await.
    CompletableFuture<Void> stopping =
        stop.thenRun(() ->
            matching.fail(new PipelineException(Reason.STOPPED, "run on " + log.name(), null)));
    try (UnitScope scope = scopes.open(Thread.ofVirtual().name("fc-fetch-", 0).factory())) {
      try {
        scope.fork(inContext(matching::await));
        for (int i = 0; i < fetchers; i++) {
          scope.fork(inContext(fetcher::run));
        }
        scope.join();
      } finally {
        matching.stop();
      }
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
      if (!matching.awaitIdle(STOP_MILLIS)) {
        LOG.warn("threads of a stopped run did not end within {} ms", STOP_MILLIS);
      }
    }
    long requested = fetcher.started() * TileClient.FULL_WIDTH;
    long total = matching.entries.sum() + matching.rejected.sum();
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
    if (matching.rejectedNames.sum() > 0) {
      LOG.info("{}: {} names cannot be matched", log.name(), matching.rejectedNames.sum());
    }
    return new RunStats(
        matching.entries.sum(),
        matching.rejected.sum(),
        matching.alerts.sum(),
        matching.bytes.sum(),
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
  }

  private interface Task {
    void run() throws Exception;
  }

  /** Gives the task's thread the logging context of this one. */
  private static Callable<?> inContext(Task task) {
    Map<String, String> mdc = MDC.getCopyOfContextMap();
    return () -> {
      if (mdc != null) {
        MDC.setContextMap(mdc);
      }
      task.run();
      return null;
    };
  }

  /** Whether an alert reaches the floor of its detector; others are not stored. */
  public boolean isStored(AlertCandidate a) {
    for (Detector d : detectors) {
      if (d.id() == a.detector()) {
        return a.score() >= d.floor();
      }
    }
    throw new IllegalArgumentException("no detector " + a.detector());
  }

  /** What the units of a worker with this pipeline live in, too. */
  public UnitScope.Kind scopes() {
    return scopes;
  }

  /** Fetches of this log that could start now. */
  int freePermits(LogInfo log) {
    return permits(log).availablePermits();
  }

  /** Fair, so that no unit waits for ever while others read the same log. */
  private Semaphore permits(LogInfo log) {
    return permits.computeIfAbsent(log.name(), name -> new Semaphore(maxFetchPerLog, true));
  }

  /** The most tiles that waited for a matching thread at once, over all runs. */
  long maxQueueSize() {
    return processor.maxWaiting();
  }
}
