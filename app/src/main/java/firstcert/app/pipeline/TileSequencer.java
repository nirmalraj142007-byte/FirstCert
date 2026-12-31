package firstcert.app.pipeline;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import firstcert.app.coord.WatermarkTracker;
import firstcert.ct.TileClient;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Consumer;

/**
 * Holds the results of tiles that finish in any order until {@link WatermarkTracker} says that they
 * may be committed, and then commits them in index order, one group at a time.
 *
 * <p>There is no thread of its own: the thread whose tile completes a group commits it, while the
 * others go on adding tiles. After a failed commit nothing more is committed.
 */
final class TileSequencer {
  private final int window;
  private final Consumer<List<TileResult>> commit;

  /** Decides what may be committed. Counts in entries. */
  private final WatermarkTracker watermark;

  /** Tiles that are not committed yet; at most {@link #window}. */
  @GuardedBy("this")
  private final Map<Long, TileResult> waiting = new HashMap<>();

  /** The first tile that is not committed. */
  @GuardedBy("this")
  private long next;

  /** Set while a thread commits, and for good once a commit has failed. */
  @GuardedBy("this")
  private boolean committing;

  /**
   * @param firstTile where the sequence starts
   * @param endTile one past its last tile
   * @param window how many tiles from the first uncommitted one on may be in work
   * @param groupSize tiles per commit; only the last group may be smaller
   * @param commit takes consecutive tiles; never called by two threads at once
   */
  TileSequencer(
      long firstTile, long endTile, int window, int groupSize, Consumer<List<TileResult>> commit) {
    if (groupSize < 1 || window < groupSize) {
      throw new IllegalArgumentException("a window of " + window + " never fills a group");
    }
    this.next = firstTile;
    this.window = window;
    this.commit = commit;
    this.watermark =
        new WatermarkTracker(
            firstTile * TileClient.FULL_WIDTH,
            endTile * TileClient.FULL_WIDTH,
            TileClient.FULL_WIDTH,
            groupSize);
  }

  /** Waits until the tile is inside the window. */
  synchronized void reserve(long tile) throws InterruptedException {
    while (tile >= next + window) {
      wait();
    }
  }

  /** Adds a finished tile and commits every group that is complete. */
  void add(TileResult tile) {
    synchronized (this) {
      long i = tile.tileIndex();
      if (i < next || i >= next + window) {
        throw new IllegalStateException("tile " + i + " is outside the window from " + next);
      }
      if (waiting.putIfAbsent(i, tile) != null) {
        throw new IllegalStateException("tile " + i + " was added twice");
      }
      watermark.complete(i * TileClient.FULL_WIDTH);
      if (committing) {
        return; // that thread looks for more groups before it stops
      }
      committing = true;
    }
    List<TileResult> group = nextGroup();
    while (!group.isEmpty()) {
      commit.accept(group);
      committed(group);
      group = nextGroup();
    }
  }

  /** The next full group; or none, and then this thread no longer commits. */
  private synchronized List<TileResult> nextGroup() {
    OptionalLong end = watermark.nextCommittableEnd(next * TileClient.FULL_WIDTH);
    if (end.isEmpty() || Thread.currentThread().isInterrupted()) {
      committing = false;
      return List.of();
    }
    return upTo(end.getAsLong());
  }

  /** The tiles from {@link #next} on that end at this entry. */
  private synchronized List<TileResult> upTo(long endEntry) {
    List<TileResult> tiles = new ArrayList<>();
    for (long i = next; i < endEntry / TileClient.FULL_WIDTH; i++) {
      TileResult t = waiting.get(i);
      if (t == null) {
        throw new IllegalStateException("tile " + i + " may be committed but has no result");
      }
      tiles.add(t);
    }
    return tiles;
  }

  private synchronized void committed(List<TileResult> group) {
    for (TileResult t : group) {
      waiting.remove(t.tileIndex());
    }
    next += group.size();
    notifyAll();
  }

  /**
   * Commits what is left, which is less than a group and only there if the run ended before its
   * last tile. No tile may be missing in between.
   */
  void finish() {
    List<TileResult> rest;
    synchronized (this) {
      rest = upTo(watermark.contiguousDoneUpto());
      if (committing || rest.size() != waiting.size()) {
        throw new IllegalStateException(
            waiting.size() + " tiles left, " + rest.size() + " of them in order from " + next);
      }
    }
    if (!rest.isEmpty()) {
      commit.accept(rest);
      committed(rest);
    }
  }
}
