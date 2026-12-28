package firstcert.core.match;

import com.google.common.hash.HashFunction;
import com.google.common.hash.Hashing;
import firstcert.core.watchlist.Watchlist;
import java.util.Arrays;

/**
 * Finds the brands within a small edit distance of a token, by symmetric deletes: if a token and a
 * brand are k edits apart, then deleting at most k characters from each can give the same string.
 *
 * <p>k is 1 for brands shorter than 10 characters and 2 from length 10. Every distinct string that
 * a brand gives by at most k deletions is a delete-key. An open-addressing table maps the
 * SipHash-2-4 value of each key to the brands that give it. A search looks up the token's own
 * deletes and computes the edit distance to every brand it finds, so a hash collision costs time
 * but never gives a wrong match.
 *
 * <p>The SipHash key is secret, like the hash base of {@link ContainmentIndex}. It goes into the
 * private index file and nowhere else.
 *
 * <p>Immutable and thread-safe; all state is in flat primitive arrays.
 */
public final class DeleteKeyIndex {
  /** Shorter tokens are not searched: they would mostly be ordinary words. */
  static final int MIN_TOKEN = 5;

  /** The longest brand (24 characters) with two added ones. */
  static final int MAX_TOKEN = 26;

  /** The shortest brand that may be two edits away. */
  private static final int LONG_BRAND = 10;

  private static final int MAX_KEYS = 1 << 29;

  /** Set in a slot whose low 31 bits are a posting list, not a brand. */
  private static final int SHARED = 1 << 31;

  private static final ThreadLocal<Candidates> CANDIDATES =
      ThreadLocal.withInitial(Candidates::new);

  final long k0;
  final long k1;

  /**
   * High 32 bits: fingerprint. Low 32 bits: brand id + 1 if one brand gives the key, as nearly
   * always, otherwise {@link #SHARED} and the number of a posting list. An empty slot is 0.
   */
  final long[] table;

  /** List i is {@code postings[postingStart[i]]} to before the start of list i + 1. */
  final int[] postingStart;

  /** Brand ids, ascending in each list. */
  final int[] postings;

  private final BrandBytes brands;
  private final HashFunction sipHash;

  DeleteKeyIndex(
      BrandBytes brands, long[] table, int[] postingStart, int[] postings, long k0, long k1) {
    this.brands = brands;
    this.table = table;
    this.postingStart = postingStart;
    this.postings = postings;
    this.k0 = k0;
    this.k1 = k1;
    this.sipHash = Hashing.sipHash24(k0, k1);
  }

  /** Builds the index; the two halves of the SipHash key must be random and kept secret. */
  public static DeleteKeyIndex build(Watchlist w, long sipK0, long sipK1) {
    return build(BrandBytes.of(w), sipK0, sipK1);
  }

  static DeleteKeyIndex build(BrandBytes brands, long k0, long k1) {
    int n = brands.length.length;
    long most = 0;
    int longest = 0;
    for (int length : brands.length) {
      most += maxDeletes(length, maxEdits(length));
      longest = Math.max(longest, length);
    }
    // The hashes of the distinct keys of brand 0, then of brand 1, and so on.
    HashFunction sipHash = Hashing.sipHash24(k0, k1);
    long[] hashes = new long[Math.toIntExact(most)];
    int[] end = new int[n];
    byte[] buffer = new byte[longest];
    int[] size = {0};
    for (int b = 0; b < n; b++) {
      int from = size[0];
      int length = brands.length[b];
      forEachDelete(
          brands.bytes,
          brands.offset[b],
          length,
          maxEdits(length),
          buffer,
          keyLength -> {
            hashes[size[0]++] = hash(sipHash, buffer, keyLength);
            return true;
          });
      size[0] = from + sortDistinct(hashes, from, size[0]);
      end[b] = size[0];
    }

    int distinct = countDistinct(hashes, size[0]);
    if (distinct > MAX_KEYS) {
      throw new IllegalArgumentException(distinct + " delete-keys are too many for one table");
    }
    long[] table = new long[Math.max(1, 2 * distinct)];

    // Store the brand of each key, and count the brands of the keys that have several. Then fill in
    // the lists. Two keys with the same fingerprint in the same place count as one key: a search
    // then sees the brands of both.
    int[] count = new int[16];
    int lists = 0;
    int i = 0;
    for (int b = 0; b < n; b++) {
      for (; i < end[b]; i++) {
        int slot = slot(table, hashes[i]);
        int value = (int) table[slot];
        if (value == 0) {
          table[slot] = entry(hashes[i], b + 1);
        } else if (value > 0) {
          if (lists == count.length) {
            count = Arrays.copyOf(count, 2 * lists);
          }
          count[lists] = 2; // this brand and the one that was in the slot
          table[slot] = entry(hashes[i], SHARED | lists++);
        } else {
          count[value & ~SHARED]++;
        }
      }
    }
    int[] postingStart = new int[lists + 1];
    for (int list = 0; list < lists; list++) {
      postingStart[list + 1] = postingStart[list] + count[list];
    }
    int[] next = Arrays.copyOf(postingStart, lists);
    int[] postings = new int[postingStart[lists]];
    i = 0;
    for (int b = 0; b < n; b++) {
      for (; i < end[b]; i++) {
        int value = (int) table[slot(table, hashes[i])];
        if (value < 0) {
          postings[next[value & ~SHARED]++] = b;
        }
      }
    }
    return new DeleteKeyIndex(brands, table, postingStart, postings, k0, k1);
  }

  private static long entry(long hash, int value) {
    return (hash & 0xFFFFFFFF00000000L) | Integer.toUnsignedLong(value);
  }

  /** Edits allowed for a brand of this length. */
  private static int maxEdits(int brandLength) {
    return brandLength < LONG_BRAND ? 1 : 2;
  }

  /**
   * Reports every brand that is 1 to k edits from the token as a TYPO match with its distance,
   * ordered by brand id. A brand that occurs unchanged inside the token is left out: that is an
   * EXACT match. The sink must not search this index itself.
   *
   * @param token a whole label or a part of it, in ASCII
   * @param tokenStart where the token starts in the label
   * @param budget pays one probe per lookup; when it runs out, brands may be missing
   */
  void findTypos(byte[] token, int labelIndex, int tokenStart, MatchSink sink, ProbeBudget budget) {
    Candidates found = collect(token, budget);
    for (int i = 0; i < found.size; i++) {
      int brand = found.ids[i];
      int offset = brands.offset[brand];
      int length = brands.length[brand];
      int k = maxEdits(length);
      int distance =
          BandedDamerauLevenshtein.distanceAtMost(
              token, 0, token.length, brands.bytes, offset, length, k);
      if (distance >= 1 && distance <= k && !occursIn(token, offset, length)) {
        sink.accept(
            brand, labelIndex, tokenStart, tokenStart + token.length, MatchType.TYPO, distance);
      }
    }
  }

  /** The brands that share a delete-key with the token, before their distance is checked. */
  int[] candidates(byte[] token) {
    Candidates found = collect(token, new ProbeBudget(Long.MAX_VALUE));
    return Arrays.copyOf(found.ids, found.size);
  }

  /** Number of distinct delete-keys; reads the whole table. */
  int keys() {
    int keys = 0;
    for (long entry : table) {
      keys += entry == 0 ? 0 : 1;
    }
    return keys;
  }

  /** Number of delete-keys that several brands give. */
  int sharedKeys() {
    return postingStart.length - 1;
  }

  private Candidates collect(byte[] token, ProbeBudget budget) {
    Candidates found = CANDIDATES.get();
    found.clear(token.length);
    // One deletion is enough for a token under 10 characters. Each edit costs the token at most one
    // deletion, and a character that only the brand has costs it none. Two edits are allowed only
    // for a brand of 10 or more; it is longer than the token, so at least one of the two edits is
    // such a character.
    int k = token.length >= LONG_BRAND ? 2 : 1;
    forEachDelete(
        token,
        0,
        token.length,
        k,
        found.buffer,
        length -> {
          if (!budget.take(1)) {
            return false;
          }
          int value = (int) table[slot(table, hash(sipHash, found.buffer, length))];
          if (value > 0) {
            found.add(value - 1);
          } else if (value < 0) {
            int list = value & ~SHARED;
            found.addAll(postings, postingStart[list], postingStart[list + 1]);
          }
          return true;
        });
    found.sortDistinct();
    return found;
  }

  private boolean occursIn(byte[] token, int brandOffset, int brandLength) {
    for (int at = 0; at + brandLength <= token.length; at++) {
      if (Arrays.equals(
          token, at, at + brandLength, brands.bytes, brandOffset, brandOffset + brandLength)) {
        return true;
      }
    }
    return false;
  }

  private static long hash(HashFunction sipHash, byte[] bytes, int length) {
    return sipHash.hashBytes(bytes, 0, length).asLong();
  }

  /** The slot that holds the fingerprint of this hash, or the empty one where it belongs. */
  private static int slot(long[] table, long hash) {
    // Multiply-high maps the low half of the hash to 0 .. table.length - 1. The high half is the
    // fingerprint: a place taken from it too would make the fingerprint tell fewer keys apart.
    int slot = (int) (((hash & 0xFFFFFFFFL) * table.length) >>> 32);
    // Ends at the latest at an empty slot: at least half of the table is empty.
    while (table[slot] != 0 && (table[slot] ^ hash) >>> 32 != 0) {
      slot = slot + 1 == table.length ? 0 : slot + 1;
    }
    return slot;
  }

  private interface DeleteVisitor {
    /** Called with the string in the first bytes of the buffer; returns false to stop. */
    boolean visit(int length);
  }

  /** An upper bound of the strings that {@link #forEachDelete} makes. */
  private static long maxDeletes(int length, int k) {
    return 1L + length + (k == 2 ? length * (length - 1L) / 2 : 0);
  }

  /**
   * Writes every string that is {@code source} without 0 to {@code k} (1 or 2) characters into the
   * buffer, one after the other. Deleting any character of a run gives the same string, so only the
   * first one is; other repetitions remain ("abab" gives "ab" three times).
   */
  private static void forEachDelete(
      byte[] source, int offset, int length, int k, byte[] buffer, DeleteVisitor visitor) {
    System.arraycopy(source, offset, buffer, 0, length);
    if (!visitor.visit(length)) {
      return;
    }
    for (int i = 0; i < length; i++) {
      if (i > 0 && source[offset + i] == source[offset + i - 1]) {
        continue;
      }
      copyWithout(source, offset, length, i, buffer);
      if (!visitor.visit(length - 1)) {
        return;
      }
      if (k < 2) {
        continue;
      }
      // Now without j as well: moving the gap one place to the right changes one byte.
      if (i + 1 < length) {
        System.arraycopy(source, offset + i + 2, buffer, i, length - i - 2);
      }
      for (int j = i + 1; j < length; j++) {
        if (j > i + 1) {
          buffer[j - 2] = source[offset + j - 1];
          if (source[offset + j] == source[offset + j - 1]) {
            continue;
          }
        }
        if (!visitor.visit(length - 2)) {
          return;
        }
      }
    }
  }

  private static void copyWithout(byte[] source, int offset, int length, int i, byte[] buffer) {
    System.arraycopy(source, offset, buffer, 0, i);
    System.arraycopy(source, offset + i + 1, buffer, i, length - i - 1);
  }

  /** Sorts a range and moves its distinct values to the front of it; returns how many. */
  private static int sortDistinct(long[] a, int from, int to) {
    Arrays.sort(a, from, to);
    int size = 0;
    for (int i = from; i < to; i++) {
      if (i == from || a[i] != a[i - 1]) {
        a[from + size++] = a[i];
      }
    }
    return size;
  }

  private static int countDistinct(long[] hashes, int size) {
    return sortDistinct(Arrays.copyOf(hashes, size), 0, size);
  }

  /** The scratch space of one search: brand ids, and the buffer for the token's deletes. */
  private static final class Candidates {
    byte[] buffer = new byte[MAX_TOKEN];
    int[] ids = new int[64];
    int size;

    void clear(int tokenLength) {
      size = 0;
      if (buffer.length < tokenLength) {
        buffer = new byte[tokenLength];
      }
    }

    void add(int brand) {
      if (size == ids.length) {
        ids = Arrays.copyOf(ids, 2 * size);
      }
      ids[size++] = brand;
    }

    void addAll(int[] postings, int from, int to) {
      int count = to - from;
      if (size + count > ids.length) {
        ids = Arrays.copyOf(ids, Math.max(size + count, 2 * ids.length));
      }
      System.arraycopy(postings, from, ids, size, count);
      size += count;
    }

    void sortDistinct() {
      Arrays.sort(ids, 0, size);
      int distinct = 0;
      for (int i = 0; i < size; i++) {
        if (i == 0 || ids[i] != ids[i - 1]) {
          ids[distinct++] = ids[i];
        }
      }
      size = distinct;
    }
  }
}
