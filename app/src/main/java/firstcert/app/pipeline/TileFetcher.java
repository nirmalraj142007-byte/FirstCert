package firstcert.app.pipeline;

import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.util.PrimitiveIterator;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.function.Consumer;
import java.util.stream.LongStream;

/**
 * Fetches the tiles of one run on virtual threads and puts them into a bounded queue.
 *
 * <p>A fetch keeps its permit until its tile is in the queue. When the workers are slow, all
 * permits end up with fetches that wait for space, so nothing more is downloaded: outside the queue
 * there are never more tiles than permits.
 */
final class TileFetcher {
  private final TileSource src;
  private final LogInfo log;
  private final Semaphore permits;
  private final AlertSink sink;
  private final BlockingQueue<FetchedTile> queue;
  private final LongAccumulator maxQueueSize;
  private final Consumer<PipelineException> onFailure;
  private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

  /** Unfinished fetches, plus one while {@link #dispatch} runs. */
  private final AtomicLong pending = new AtomicLong(1);

  /**
   * @param permits limits the fetches in flight; shared by all runs that read this log
   * @param sink asked for room before each fetch
   * @param onFailure called when a tile cannot be delivered; the caller then has to {@link #stop}
   */
  TileFetcher(
      TileSource src,
      LogInfo log,
      Semaphore permits,
      AlertSink sink,
      BlockingQueue<FetchedTile> queue,
      LongAccumulator maxQueueSize,
      Consumer<PipelineException> onFailure) {
    this.src = src;
    this.log = log;
    this.permits = permits;
    this.sink = sink;
    this.queue = queue;
    this.maxQueueSize = maxQueueSize;
    this.onFailure = onFailure;
  }

  /**
   * Starts fetching full tiles, in the background and in no particular order.
   *
   * @param ends number of {@link FetchedTile#END} markers to put after the last tile
   */
  void start(LongStream tileIndexes, int ends) {
    threads.execute(() -> guarded("cannot start fetches", () -> dispatch(tileIndexes, ends)));
  }

  /** Interrupts everything in flight. */
  ExecutorService stop() {
    threads.shutdownNow();
    return threads;
  }

  /** Takes the permit before it starts a thread, so a long range does not start them all. */
  private void dispatch(LongStream tileIndexes, int ends) throws InterruptedException {
    PrimitiveIterator.OfLong tiles = tileIndexes.iterator();
    while (tiles.hasNext()) {
      long tile = tiles.nextLong();
      sink.reserve(tile);
      permits.acquire();
      boolean started = false;
      try {
        pending.incrementAndGet();
        threads.execute(
            () -> guarded("tile " + tile + " of " + log.name(), () -> fetch(tile, ends)));
        started = true;
      } finally {
        if (!started) {
          permits.release();
        }
      }
    }
    finished(ends);
  }

  private void fetch(long tileIndex, int ends) throws InterruptedException {
    try {
      DecodedTile tile = src.fetch(log, tileIndex, TileClient.FULL_WIDTH);
      if (threads.isShutdown()) {
        return; // the source may have swallowed the interrupt
      }
      queue.put(new FetchedTile(log.name(), tileIndex, tile));
      maxQueueSize.accumulate(queue.size());
    } finally {
      permits.release();
    }
    finished(ends);
  }

  /** The last one to finish ends the stream. Not reached after a failure. */
  private void finished(int ends) throws InterruptedException {
    if (pending.decrementAndGet() == 0) {
      for (int i = 0; i < ends; i++) {
        queue.put(FetchedTile.END);
      }
    }
  }

  private interface Task {
    void run() throws InterruptedException;
  }

  private void guarded(String what, Task task) {
    try {
      task.run();
    } catch (Throwable t) {
      onFailure.accept(new PipelineException(Reason.FETCH_FAILED, what, t));
    }
  }
}
