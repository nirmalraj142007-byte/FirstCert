package firstcert.app.pipeline;

import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Fetches the tiles of one run and hands them to the matching threads. Several threads call {@link
 * #run}, and each fetches one tile after the other.
 *
 * <p>A fetch keeps its permit until its tile has room to wait for a matching thread. When these are
 * slow, all permits end up with fetches that wait for room, so nothing more is downloaded: outside
 * the room there are never more tiles than permits.
 */
final class TileFetcher {
  private final TileSource src;
  private final LogInfo log;
  private final long fromTile;
  private final long toTile;
  private final Semaphore permits;
  private final AlertSink sink;
  private final EntryProcessor.Run matching;
  private final BooleanSupplier draining;
  private final AtomicLong next;

  /**
   * @param permits limits the fetches in flight; shared by all runs that read this log
   * @param sink asked for room before each fetch
   * @param draining when true, no further tile is started
   */
  TileFetcher(
      TileSource src,
      LogInfo log,
      long fromTile,
      long toTile,
      Semaphore permits,
      AlertSink sink,
      EntryProcessor.Run matching,
      BooleanSupplier draining) {
    this.src = src;
    this.log = log;
    this.fromTile = fromTile;
    this.toTile = toTile;
    this.permits = permits;
    this.sink = sink;
    this.matching = matching;
    this.draining = draining;
    this.next = new AtomicLong(fromTile);
  }

  /** Tiles that were started, without a gap from the first one on. */
  long started() {
    return next.get() - fromTile;
  }

  /**
   * Fetches tiles until there are none left.
   *
   * @throws PipelineException if one cannot be delivered
   */
  void run() {
    // A source may swallow the interrupt that ends this thread, hence isStopped.
    while (!draining.getAsBoolean() && !matching.isStopped()) {
      long tile = next.getAndUpdate(t -> Math.min(t + 1, toTile));
      if (tile == toTile) {
        break;
      }
      try {
        fetch(tile);
      } catch (Throwable t) {
        throw new PipelineException(Reason.FETCH_FAILED, "tile " + tile + " of " + log.name(), t);
      }
    }
    matching.fetcherDone();
  }

  private void fetch(long tile) throws InterruptedException {
    sink.reserve(tile);
    permits.acquire();
    try {
      DecodedTile decoded = src.fetch(log, tile, TileClient.FULL_WIDTH);
      matching.submit(new FetchedTile(log.name(), tile, decoded));
    } finally {
      permits.release();
    }
  }
}
