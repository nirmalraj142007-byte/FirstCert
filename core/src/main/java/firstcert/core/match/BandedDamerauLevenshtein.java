package firstcert.core.match;

/**
 * The optimal string alignment distance up to a small limit: insertions, deletions, substitutions
 * and swaps of two adjacent characters, where no part of a string is edited twice.
 */
public final class BandedDamerauLevenshtein {
  /** Three rows of the band per thread, grown on demand. */
  private static final ThreadLocal<int[]> SCRATCH = ThreadLocal.withInitial(() -> new int[3 * 7]);

  private BandedDamerauLevenshtein() {}

  /**
   * The distance of two byte ranges if it is at most {@code k}, otherwise {@code k + 1}. Takes O(k
   * * min(aLen, bLen)) time and allocates nothing.
   */
  public static int distanceAtMost(
      byte[] a, int aOff, int aLen, byte[] b, int bOff, int bLen, int k) {
    if (k < 0) {
      throw new IllegalArgumentException("k must not be negative, got " + k);
    }
    int over = k + 1;
    if (Math.abs(aLen - bLen) > k) {
      return over;
    }
    // Cell c of row i is column j = i + c - k of the full table; cells outside the band are over k.
    // The width is the band plus one cell that always holds "over".
    int width = 2 * k + 2;
    int[] rows = SCRATCH.get();
    if (rows.length < 3 * width) {
      rows = new int[3 * width];
      SCRATCH.set(rows);
    }
    int beforePrevious = 0;
    int previous = width;
    int current = 2 * width;
    for (int c = 0; c < width; c++) {
      rows[beforePrevious + c] = over;
      rows[previous + c] = c >= k && c - k <= bLen && c <= 2 * k ? c - k : over;
    }
    for (int i = 1; i <= aLen; i++) {
      int smallest = over;
      int left = over;
      for (int c = 0; c <= 2 * k; c++) {
        int j = i + c - k;
        int d;
        if (j < 0 || j > bLen) {
          d = over;
        } else if (j == 0) {
          d = i;
        } else {
          byte x = a[aOff + i - 1];
          byte y = b[bOff + j - 1];
          d = rows[previous + c] + (x == y ? 0 : 1);
          d = Math.min(d, Math.min(left, rows[previous + c + 1]) + 1);
          if (i > 1 && j > 1 && x == b[bOff + j - 2] && a[aOff + i - 2] == y) {
            d = Math.min(d, rows[beforePrevious + c] + 1);
          }
        }
        rows[current + c] = d;
        left = d;
        smallest = Math.min(smallest, d);
      }
      // A swap skips a row, but the row it skips then has a value at most as large.
      if (smallest > k) {
        return over;
      }
      rows[current + width - 1] = over;
      int oldest = beforePrevious;
      beforePrevious = previous;
      previous = current;
      current = oldest;
    }
    return Math.min(rows[previous + bLen - aLen + k], over);
  }
}
