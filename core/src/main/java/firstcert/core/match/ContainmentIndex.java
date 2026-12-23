package firstcert.core.match;

import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * Finds every brand that occurs inside a label.
 *
 * <p>For each distinct brand length a 64-bit polynomial hash (modulo 2^64) rolls over the label and
 * each window is looked up in an open-addressing table of brand hashes. A hit is reported only
 * after its bytes were compared, so hash collisions cost time but never give a wrong match.
 *
 * <p>The hash base is secret: whoever knows it can construct labels that collide on purpose. It
 * goes into the private index file and nowhere else.
 *
 * <p>Immutable and thread-safe; all state is in flat primitive arrays.
 */
public final class ContainmentIndex {
  final byte[] brandBytes;
  final int[] brandOffset;
  final int[] brandLength;

  /** Ascending. */
  final int[] distinctLengths;

  /** High 32 bits: fingerprint; low 32 bits: brand id + 1. An empty slot is 0. */
  final long[] table;

  /** {@code basePowers[i]} is base^i. */
  private final long[] basePowers;

  ContainmentIndex(
      byte[] brandBytes,
      int[] brandOffset,
      int[] brandLength,
      int[] distinctLengths,
      long[] table,
      long base) {
    if ((base & 1) == 0) {
      throw new IllegalArgumentException("the hash base must be odd");
    }
    this.brandBytes = brandBytes;
    this.brandOffset = brandOffset;
    this.brandLength = brandLength;
    this.distinctLengths = distinctLengths;
    this.table = table;
    int longest = distinctLengths.length == 0 ? 1 : distinctLengths[distinctLengths.length - 1];
    this.basePowers = new long[Math.max(2, longest)];
    basePowers[0] = 1;
    for (int i = 1; i < basePowers.length; i++) {
      basePowers[i] = basePowers[i - 1] * base;
    }
  }

  /**
   * Builds the index.
   *
   * @param base an odd number, chosen at random for each build and kept secret
   */
  public static ContainmentIndex build(Watchlist w, long base) {
    List<Brand> brands = w.brands();
    int n = brands.size();
    int[] offset = new int[n];
    int[] length = new int[n];
    int total = 0;
    for (int i = 0; i < n; i++) {
      offset[i] = total;
      length[i] = brands.get(i).label().length();
      total += length[i];
    }
    byte[] bytes = new byte[total];
    for (int i = 0; i < n; i++) {
      byte[] label = brands.get(i).label().getBytes(StandardCharsets.US_ASCII);
      System.arraycopy(label, 0, bytes, offset[i], label.length);
    }
    int[] distinct = Arrays.stream(length).distinct().sorted().toArray();
    long[] table = new long[nextPowerOfTwo(Math.max(1, 2 * n))];
    ContainmentIndex index = new ContainmentIndex(bytes, offset, length, distinct, table, base);
    for (int i = 0; i < n; i++) {
      index.insert(i);
    }
    return index;
  }

  private void insert(int brandId) {
    long mixed = mix(hash(brandBytes, brandOffset[brandId], brandLength[brandId]));
    int mask = table.length - 1;
    int slot = (int) mixed & mask;
    while (table[slot] != 0) {
      slot = (slot + 1) & mask;
    }
    table[slot] = (mixed & 0xFFFFFFFF00000000L) | (brandId + 1);
  }

  /** Reports every occurrence of every brand in the label (ASCII bytes) as an EXACT match. */
  public void find(byte[] label, int labelIndex, MatchSink sink) {
    find(label, labelIndex, sink, Long.MAX_VALUE);
  }

  /**
   * Like {@link #find(byte[], int, MatchSink)}, but stops after {@code maxProbes} table lookups.
   */
  void find(byte[] label, int labelIndex, MatchSink sink, long maxProbes) {
    scan(
        label,
        maxProbes,
        (brandId, start, length) -> {
          if (!verify(brandId, label, start, length)) {
            return false;
          }
          sink.accept(brandId, labelIndex, start, start + length, MatchType.EXACT, 0);
          return true;
        });
  }

  /**
   * Reports every table hit before its bytes are compared: all matches, plus rare fingerprint
   * collisions. Each value unpacks with {@link #candidateBrand} and {@link #candidateStart}.
   */
  public void candidates(byte[] label, LongConsumer out) {
    scan(
        label,
        Long.MAX_VALUE,
        (brandId, start, length) -> {
          out.accept(((long) start << 32) | brandId);
          return false;
        });
  }

  /** The brand id of a value from {@link #candidates}. */
  public static int candidateBrand(long candidate) {
    return (int) candidate;
  }

  /** The start position of a value from {@link #candidates}. */
  public static int candidateStart(long candidate) {
    return (int) (candidate >>> 32);
  }

  /** Table lookups that a full search of a label of this length needs. */
  long probes(int labelLength) {
    long probes = 0;
    for (int length : distinctLengths) {
      probes += Math.max(0, labelLength - length + 1);
    }
    return probes;
  }

  /** The hash base, for {@link IndexFile} only. */
  long base() {
    return basePowers[1];
  }

  private interface CandidateVisitor {
    /** Returns true if this is the brand in the window; labels are distinct, so the only one. */
    boolean visit(int brandId, int start, int length);
  }

  private void scan(byte[] label, long maxProbes, CandidateVisitor visitor) {
    long budget = maxProbes;
    long base = basePowers[1];
    for (int length : distinctLengths) {
      if (length > label.length) {
        return;
      }
      long leading = basePowers[length - 1];
      long hash = hash(label, 0, length);
      for (int start = 0; ; start++) {
        if (budget-- <= 0) {
          return;
        }
        probe(mix(hash), start, length, visitor);
        if (start + length == label.length) {
          break;
        }
        hash = (hash - label[start] * leading) * base + label[start + length];
      }
    }
  }

  private void probe(long mixed, int start, int length, CandidateVisitor visitor) {
    int mask = table.length - 1;
    int slot = (int) mixed & mask;
    // Ends at the latest at an empty slot: at least half of the table is empty.
    for (long entry = table[slot]; entry != 0; entry = table[slot]) {
      if ((entry ^ mixed) >>> 32 == 0 && visitor.visit((int) entry - 1, start, length)) {
        return;
      }
      slot = (slot + 1) & mask;
    }
  }

  private boolean verify(int brandId, byte[] label, int start, int length) {
    int offset = brandOffset[brandId];
    return brandLength[brandId] == length
        && Arrays.equals(label, start, start + length, brandBytes, offset, offset + length);
  }

  private long hash(byte[] bytes, int from, int length) {
    long base = basePowers[1];
    long h = 0;
    for (int i = from; i < from + length; i++) {
      h = h * base + bytes[i];
    }
    return h;
  }

  /**
   * The 64-bit finalizer of MurmurHash3. Modulo 2^64 the low bits of the polynomial depend only on
   * the low bits of the characters, so they cannot select a slot directly.
   */
  private static long mix(long h) {
    h = (h ^ (h >>> 33)) * 0xff51afd7ed558ccdL;
    h = (h ^ (h >>> 33)) * 0xc4ceb9fe1a85ec53L;
    return h ^ (h >>> 33);
  }

  private static int nextPowerOfTwo(int n) {
    return n <= 1 ? 1 : Integer.highestOneBit(n - 1) << 1;
  }
}
