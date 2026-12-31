package firstcert.app.pipeline;

/** Receives the results of a run. Any exception stops the run. */
@FunctionalInterface
public interface AlertSink {
  /**
   * Takes the result of one tile, also when it has no alerts. Called by several worker threads at
   * once, in no particular tile order.
   */
  void accept(TileResult tile);

  /**
   * Waits until the sink has room for the result of a tile. Called before the tile is fetched, by
   * several threads at once; every earlier tile has been started by then. A sink that puts tiles
   * back in order must limit them here: if {@link #accept} waited instead, every worker could end
   * up waiting for a tile that is still behind them in the queue.
   */
  default void reserve(long tileIndex) throws InterruptedException {}

  /** Called once, after {@link #accept} has returned for every tile of a successful run. */
  default void finish() {}
}
