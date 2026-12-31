package firstcert.ct;

import firstcert.ct.MalformedEntryException.Reason;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Decodes static-ct-api data tiles: a sequence of {@code TileLeaf} structures.
 *
 * <pre>
 * struct {
 *   TimestampedEntry timestamped_entry;            // RFC 6962 3.4
 *   select (entry_type) {
 *     case x509_entry: Empty;
 *     case precert_entry: ASN.1Cert pre_certificate;
 *   };
 *   Fingerprint certificate_chain&lt;0..2^16-1&gt;;   // opaque Fingerprint[32]
 * } TileLeaf;
 * </pre>
 *
 * Malformed input never throws: an oversized entry with intact framing is rejected alone; any other
 * framing error rejects the rest of the tile as one {@link Rejected} record.
 */
public final class LeafDecoder {
  /** Cap on one TileLeaf, in bytes. */
  public static final int MAX_ENTRY_BYTES = 64 * 1024;

  private static final int HASH_LEN = 32;

  private LeafDecoder() {}

  /** Entries that could not be decoded, starting at {@code offset} and log index {@code index}. */
  public record Rejected(Reason reason, int offset, long index, int count) {}

  /**
   * The result of decoding one tile.
   *
   * @param bytes size of the tile, uncompressed
   */
  public record DecodedTile(List<LogEntry> entries, List<Rejected> rejected, int bytes) {}

  /** Decodes a full tile (256 entries expected) whose first entry has log index firstIndex. */
  public static DecodedTile decode(byte[] tile, long firstIndex) {
    return decode(tile, firstIndex, TileClient.FULL_WIDTH);
  }

  /**
   * Decodes a tile of {@code width} entries; width only sets the count of a rest-of-tile rejection.
   */
  public static DecodedTile decode(byte[] tile, long firstIndex, int width) {
    MessageDigest sha = sha256();
    List<LogEntry> entries = new ArrayList<>();
    List<Rejected> rejected = new ArrayList<>();
    if (tile.length == 0) {
      rejected.add(new Rejected(Reason.TRUNCATED, 0, firstIndex, Math.max(1, width)));
      return new DecodedTile(List.of(), List.copyOf(rejected), 0);
    }
    int pos = 0;
    long index = firstIndex;
    int seen = 0;
    while (pos < tile.length) {
      Parsed p;
      try {
        p = parseOne(tile, pos);
      } catch (MalformedEntryException e) {
        rejected.add(new Rejected(e.reason(), pos, index, Math.max(1, width - seen)));
        break;
      }
      if (p.oversized) {
        rejected.add(new Rejected(Reason.OVERSIZED, pos, index, 1));
      } else {
        entries.add(p.toEntry(tile, index, sha));
      }
      pos = p.end;
      index++;
      seen++;
    }
    return new DecodedTile(List.copyOf(entries), List.copyOf(rejected), tile.length);
  }

  /**
   * Decodes a fetched tile and checks that all its entries are accounted for: decoded plus rejected
   * is always {@code width} in the result.
   *
   * @throws TileEntryCountException if the tile holds another number of entries
   */
  public static DecodedTile decodeTile(byte[] tile, String log, long tileIndex, int width) {
    DecodedTile d = decode(tile, tileIndex * TileClient.FULL_WIDTH, width);
    long actual = d.entries().size() + d.rejected().stream().mapToLong(Rejected::count).sum();
    if (actual != width) {
      throw new TileEntryCountException(log, tileIndex, width, actual);
    }
    return d;
  }

  private static Parsed parseOne(byte[] b, int start) {
    Cursor c = new Cursor(b, start);
    long timestamp = c.u64();
    int typeCode = c.u16();
    EntryType type;
    int ikhOff = -1;
    if (typeCode == 0) {
      type = EntryType.X509_ENTRY;
    } else if (typeCode == 1) {
      type = EntryType.PRECERT_ENTRY;
      ikhOff = c.pos;
      c.skip(HASH_LEN);
    } else {
      throw new MalformedEntryException(Reason.BAD_ENTRY_TYPE, start, "entry_type " + typeCode);
    }
    int certLen = c.vectorLength(3, 1);
    int certOff = c.pos;
    c.skip(certLen);
    c.skip(c.vectorLength(2, 0)); // CtExtensions
    int timestampedEntryEnd = c.pos;
    if (type == EntryType.PRECERT_ENTRY) {
      c.skip(c.vectorLength(3, 1)); // pre_certificate
    }
    int chainLen = c.vectorLength(2, 0);
    if (chainLen % HASH_LEN != 0) {
      throw new MalformedEntryException(
          Reason.BAD_LENGTH, c.pos, "certificate_chain length " + chainLen);
    }
    int chainOff = c.pos;
    c.skip(chainLen);
    return new Parsed(
        start,
        c.pos,
        c.oversized,
        timestamp,
        type,
        ikhOff,
        certOff,
        certLen,
        timestampedEntryEnd,
        chainOff,
        chainLen / HASH_LEN);
  }

  private record Parsed(
      int start,
      int end,
      boolean oversized,
      long timestamp,
      EntryType type,
      int issuerKeyHashOff,
      int certOff,
      int certLen,
      int timestampedEntryEnd,
      int chainOff,
      int chainCount) {

    LogEntry toEntry(byte[] b, long index, MessageDigest sha) {
      List<byte[]> chain = new ArrayList<>(chainCount);
      for (int i = 0; i < chainCount; i++) {
        int off = chainOff + i * HASH_LEN;
        chain.add(Arrays.copyOfRange(b, off, off + HASH_LEN));
      }
      byte[] ikh =
          issuerKeyHashOff < 0
              ? new byte[0]
              : Arrays.copyOfRange(b, issuerKeyHashOff, issuerKeyHashOff + HASH_LEN);
      // MerkleTreeLeaf = version v1(0) || leaf_type timestamped_entry(0) || TimestampedEntry.
      sha.reset();
      sha.update(new byte[] {0x00, 0x00, 0x00});
      sha.update(b, start, timestampedEntryEnd - start);
      return new LogEntry(
          index,
          timestamp,
          type,
          Arrays.copyOfRange(b, certOff, certOff + certLen),
          ikh,
          List.copyOf(chain),
          sha.digest());
    }
  }

  /** Bounds-checked big-endian reader over one entry. */
  private static final class Cursor {
    private final byte[] b;
    private final int start;
    int pos;
    boolean oversized;

    Cursor(byte[] b, int start) {
      this.b = b;
      this.start = start;
      this.pos = start;
    }

    /**
     * Checks that n more bytes exist. Past the 64 KiB cap the entry is marked oversized if the
     * bytes are present (framing intact), else the rest of the tile is unusable.
     */
    void need(long n) {
      long end = (long) pos + n;
      if (end - start > MAX_ENTRY_BYTES) {
        if (end > b.length) {
          throw new MalformedEntryException(
              Reason.OVERSIZED, start, "entry would be " + (end - start) + " bytes");
        }
        oversized = true;
      }
      if (end > b.length) {
        throw new MalformedEntryException(
            Reason.TRUNCATED,
            start,
            "need " + n + " bytes at " + pos + ", have " + (b.length - pos));
      }
    }

    void skip(int n) {
      need(n);
      pos += n;
    }

    long u64() {
      need(8);
      long v = 0;
      for (int i = 0; i < 8; i++) {
        v = (v << 8) | (b[pos++] & 0xFF);
      }
      return v;
    }

    int u16() {
      return (int) uint(2);
    }

    long uint(int bytes) {
      need(bytes);
      long v = 0;
      for (int i = 0; i < bytes; i++) {
        v = (v << 8) | (b[pos++] & 0xFF);
      }
      return v;
    }

    /** Reads a length prefix of lenBytes bytes; lengths below min are BAD_LENGTH. */
    int vectorLength(int lenBytes, int min) {
      int at = pos;
      int len = (int) uint(lenBytes);
      if (len < min) {
        throw new MalformedEntryException(Reason.BAD_LENGTH, at, "vector length " + len);
      }
      return len;
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 missing from the JDK", e);
    }
  }
}
