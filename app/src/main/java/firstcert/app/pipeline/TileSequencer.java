package firstcert.app.pipeline;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Puts tiles that finish in any order back into index order and commits them in groups without
 * gaps, one group at a time.
 *
 * <p>There is no thread of its own: the worker whose tile completes a group commits it, while the
 * others go on adding tiles. After a failed commit nothing more is committed.
 */
final class TileSequencer {
  private final int window;
  private final int groupSize;
  private final Consumer<List<TileResult>> commit;

  /** Tiles that are not committed yet; at most {@link #window}. Guarded by this. */
  private final Map<Long, TileResult> waiting = new HashMap<>();

  /** The first tile that is not committed. Guarded by this. */
  private long next;

  /** Set while a thread commits, and for good once a commit has failed. Guarded by this. */
  private boolean committing;

  /**
   * @param firstTile where the sequence starts
   * @param window how many tiles from the first uncommitted one on may be in work
   * @param groupSize tiles per commit; only the last group may be smaller
   * @param commit takes consecutive tiles; never called by two threads at once
   */
  TileSequencer(long firstTile, int window, int groupSize, Consumer<List<TileResult>> commit) {
    if (groupSize < 1 || window < groupSize) {
      throw new IllegalArgumentException("a window of " + window + " never fills a group");
    }
    this.next = firstTile;
    this.window = window;
    this.groupSize = groupSize;
    this.commit = commit;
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
    List<TileResult> group = ready(groupSize);
    if (group.size() < groupSize || Thread.currentThread().isInterrupted()) {
      committing = false;
      return List.of();
    }
    return group;
  }

  private synchronized void committed(List<TileResult> group) {
    for (TileResult t : group) {
      waiting.remove(t.tileIndex());
    }
    next += group.size();
    notifyAll();
  }

  /** The finished tiles from {@link #next} up to the first gap, at most {@code max}. */
  private synchronized List<TileResult> ready(int max) {
    List<TileResult> tiles = new ArrayList<>();
    for (TileResult t = waiting.get(next); t != null && tiles.size() < max; ) {
      tiles.add(t);
      t = waiting.get(next + tiles.size());
    }
    return tiles;
  }

  /** Commits the last, smaller group. All tiles must have been added. */
  void finish() {
    List<TileResult> rest;
    synchronized (this) {
      rest = ready(groupSize);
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
