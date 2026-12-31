package firstcert.app.coord;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.util.BitSet;
import java.util.OptionalLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Which entries of a work unit are finished, and how far they may be committed: batches finish in
 * any order, but {@code done_upto} may only move over entries without a gap.
 *
 * <p>Only index arithmetic. It keeps no results and calls nobody, so its lock is never held for
 * long. Thread-safe.
 */
public final class WatermarkTracker {
  private final long startIdx;
  private final long endIdx;
  private final int batchEntries;
  private final int commitBatches;

  private final ReentrantLock lock = new ReentrantLock();

  /** Finished batches, numbered from 0. */
  @GuardedBy("lock")
  private final BitSet done = new BitSet();

  /** Number of finished batches before the first gap. */
  @GuardedBy("lock")
  private int contiguous;

  /**
   * @param startIdx first entry that is not committed yet
   * @param endIdx one past the last entry
   * @param batchEntries entries that finish together; the last batch may be smaller
   * @param commitBatches batches that are committed together; the last commit may be smaller
   */
  public WatermarkTracker(long startIdx, long endIdx, int batchEntries, int commitBatches) {
    if (startIdx < 0 || endIdx < startIdx || batchEntries < 1 || commitBatches < 1) {
      throw new IllegalArgumentException(
          "entries " + startIdx + " to " + endIdx + ", " + commitBatches + " x " + batchEntries);
    }
    this.startIdx = startIdx;
    this.endIdx = endIdx;
    this.batchEntries = batchEntries;
    this.commitBatches = commitBatches;
  }

  /** Marks a batch as finished. Doing so again changes nothing. */
  public void complete(long batchStart) {
    long offset = batchStart - startIdx;
    if (offset < 0 || batchStart >= endIdx || offset % batchEntries != 0) {
      throw new IllegalArgumentException(
          "no batch starts at " + batchStart + " in " + startIdx + " to " + endIdx);
    }
    int batch = Math.toIntExact(offset / batchEntries);
    lock.lock();
    try {
      done.set(batch);
      contiguous = done.nextClearBit(contiguous);
    } finally {
      lock.unlock();
    }
  }

  /** One past the last entry before the first gap. */
  public long contiguousDoneUpto() {
    lock.lock();
    try {
      return Math.min(endIdx, startIdx + (long) contiguous * batchEntries);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Where the next commit ends, or empty if the entries for a whole one are not finished yet.
   *
   * @param committedUpto one past the last committed entry, the end of an earlier commit
   */
  public OptionalLong nextCommittableEnd(long committedUpto) {
    long end = Math.min(endIdx, committedUpto + (long) commitBatches * batchEntries);
    return end > committedUpto && contiguousDoneUpto() >= end
        ? OptionalLong.of(end)
        : OptionalLong.empty();
  }
}
