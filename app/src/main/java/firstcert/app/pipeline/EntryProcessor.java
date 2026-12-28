package firstcert.app.pipeline;

import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.Scorer;
import firstcert.ct.CertNames;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LogEntry;
import firstcert.ct.MalformedEntryException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Parses and matches the tiles of one run on a fixed pool of platform threads. */
final class EntryProcessor {
  private static final Logger LOG = LoggerFactory.getLogger(EntryProcessor.class);

  private final BrandIndex index;
  private final Scorer scorer;
  private final Normalizer normalizer;
  private final int threadCount;
  private final BlockingQueue<FetchedTile> queue;
  private final AlertSink sink;
  private final Runnable onDone;
  private final Consumer<PipelineException> onFailure;
  private final ExecutorService threads;
  private final AtomicInteger running;

  /** The logging context of the thread that started the run, for the lines the workers log. */
  private final @Nullable Map<String, String> mdc = MDC.getCopyOfContextMap();

  final LongAdder entries = new LongAdder();
  final LongAdder rejected = new LongAdder();
  final LongAdder rejectedNames = new LongAdder();
  final LongAdder alerts = new LongAdder();

  /**
   * @param onDone called once, when every worker has received {@link FetchedTile#END}
   * @param onFailure called when a worker fails; the caller then has to {@link #stop}
   */
  EntryProcessor(
      BrandIndex index,
      Scorer scorer,
      Normalizer normalizer,
      int threadCount,
      BlockingQueue<FetchedTile> queue,
      AlertSink sink,
      Runnable onDone,
      Consumer<PipelineException> onFailure) {
    this.index = index;
    this.scorer = scorer;
    this.normalizer = normalizer;
    this.threadCount = threadCount;
    this.queue = queue;
    this.sink = sink;
    this.onDone = onDone;
    this.onFailure = onFailure;
    this.running = new AtomicInteger(threadCount);
    // Daemons: a worker stuck in a sink must not keep the process alive after the run failed.
    this.threads =
        Executors.newFixedThreadPool(
            threadCount, Thread.ofPlatform().daemon().name("fc-match-", 0).factory());
  }

  void start() {
    for (int i = 0; i < threadCount; i++) {
      threads.execute(this::work);
    }
  }

  /** Interrupts the workers. */
  ExecutorService stop() {
    threads.shutdownNow();
    return threads;
  }

  private void work() {
    if (mdc != null) {
      MDC.setContextMap(mdc);
    }
    try {
      for (FetchedTile t = queue.take(); !t.isEnd(); t = queue.take()) {
        handle(t);
        if (threads.isShutdown()) {
          return; // the sink may have swallowed the interrupt
        }
      }
    } catch (PipelineException e) {
      onFailure.accept(e);
      return;
    } catch (Throwable t) {
      onFailure.accept(new PipelineException(Reason.PROCESSING_FAILED, "worker failed", t));
      return;
    }
    if (running.decrementAndGet() == 0) {
      onDone.run();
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
  }

  /** Matches every name of every entry. Malformed entries are returned, not thrown. */
  TileResult process(FetchedTile t) {
    List<AlertCandidate> alerts = new ArrayList<>();
    List<Rejected> rejected = new ArrayList<>();
    int entries = 0;
    int rejectedNames = 0;
    for (LeafDecoder.Rejected r : t.tile().rejected()) {
      rejected.add(
          new Rejected(t.log(), r.index(), r.count(), r.reason(), "at byte " + r.offset()));
    }
    for (LogEntry e : t.tile().entries()) {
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
      // Most certificates list both x.com and *.x.com, which are the same name here.
      Set<String> seen = new HashSet<>();
      for (String s : raw) {
        if (!(normalizer.normalize(s) instanceof Normalized(NormalizedName n))) {
          rejectedNames++;
        } else if (seen.add(n.ascii())) {
          List<Match> matches = index.match(n);
          double[] scores = scorer.scores(n, matches);
          for (int i = 0; i < scores.length; i++) {
            alerts.add(
                new AlertCandidate(
                    t.log(),
                    e.index(),
                    e.leafHash(),
                    e.timestampMillis(),
                    n.ascii(),
                    n.skeleton(),
                    n.registrable(),
                    matches.get(i),
                    scores[i]));
          }
        }
      }
    }
    return new TileResult(t.log(), t.tileIndex(), entries, alerts, rejected, rejectedNames);
  }
}
