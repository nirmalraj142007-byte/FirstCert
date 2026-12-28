package firstcert.core.match;

import firstcert.core.match.IndexCorruptException.Reason;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * The index on disk. All numbers are big-endian:
 *
 * <pre>
 * "FCIX" | int version = 4 | 32-byte watchlist SHA-256 | long hash base
 * sections, each: int byte count | bytes
 *   brand bytes, brand offsets, brand lengths, distinct lengths, table,
 *   brand Tranco ranks, brand tiers, Tranco list id, Tranco file SHA-256,
 *   SipHash key (two longs),
 *   Tranco fingerprints,
 *   delete-key table, posting starts, postings, delete-key SipHash key (two longs),
 *   end marker "XICF"
 * int CRC32C of everything before it
 * </pre>
 *
 * <p>The file is private: it holds the hash base and the two SipHash keys. It is created readable
 * by its owner only.
 */
public final class IndexFile {
  private static final int MAGIC = 0x46434958; // "FCIX"
  private static final int END = 0x58494346; // "XICF"
  private static final int VERSION = 4;
  private static final int SHA_BYTES = 32;
  private static final int HEADER = 4 + 4 + SHA_BYTES + 8;
  private static final int TRAILER = 4;
  private static final int SECTIONS = 16;

  /** Bytes read or written at once: the file of 200,000 brands has 160 MB. */
  private static final int PIECE = 1 << 16;

  private IndexFile() {}

  /** Writes the index to a temporary file next to {@code p}, then moves it into place. */
  public static void write(BrandIndex i, Path p) {
    try {
      Path dir = p.toAbsolutePath().getParent();
      if (dir == null) {
        throw new IllegalArgumentException("not a file path: " + p);
      }
      Files.createDirectories(dir);
      // createTempFile makes the file readable by its owner only, and the move keeps that.
      Path tmp = Files.createTempFile(dir, ".index", ".fcix");
      try {
        try (FileChannel out = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
          encode(i, new Writer(out));
          out.force(true);
        }
        Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE);
      } finally {
        Files.deleteIfExists(tmp);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write index " + p, e);
    }
  }

  /**
   * Reads an index. The file is read twice: nothing in it is used, not even a length, before the
   * checksum of all of it is known to be right.
   *
   * @throws IndexCorruptException if the file is damaged or not an index of this version
   */
  public static BrandIndex read(Path p) {
    // Both passes see the same file, even if another process replaces it: write() moves a new one.
    try (FileChannel in = FileChannel.open(p, StandardOpenOption.READ)) {
      check(in, p);
      return decode(new Reader(in, p));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read index " + p, e);
    }
  }

  private static void encode(BrandIndex index, Writer out) throws IOException {
    Watchlist w = index.watchlist();
    ContainmentIndex c = index.containment();
    DeleteKeyIndex d = index.deleteKeys();
    out.putInt(MAGIC);
    out.putInt(VERSION);
    out.put(w.sha256());
    out.putLong(c.base());
    out.section(c.brandBytes);
    out.section(c.brandOffset);
    out.section(c.brandLength);
    out.section(c.distinctLengths);
    out.section(c.table);
    out.section(w.brands().stream().mapToInt(Brand::trancoRank).toArray());
    out.section(w.brands().stream().mapToInt(Brand::tier).toArray());
    out.section(w.trancoListId().getBytes(StandardCharsets.US_ASCII));
    out.section(HexFormat.of().parseHex(w.trancoFileSha256()));
    out.section(new long[] {index.tranco().k0, index.tranco().k1});
    out.section(index.tranco().fingerprints);
    out.section(d.table);
    out.section(d.postingStart);
    out.section(d.postings);
    out.section(new long[] {d.k0, d.k1});
    out.section(new int[] {END});
    out.finish();
  }

  private static BrandIndex decode(Reader in) throws IOException {
    in.skip(8 + SHA_BYTES);
    final long base = in.getLong();
    byte[] brandBytes = in.bytes();
    int[] brandOffset = in.ints();
    int[] brandLength = in.ints();
    int[] distinctLengths = in.ints();
    long[] table = in.longs();
    int[] ranks = in.ints();
    int[] tiers = in.ints();
    String listId = new String(in.bytes(), StandardCharsets.US_ASCII);
    String fileSha256 = HexFormat.of().formatHex(in.bytes());
    long[] key = in.longs();
    long[] fingerprints = in.longs();
    long[] deleteTable = in.longs();
    int[] postingStart = in.ints();
    int[] postings = in.ints();
    long[] deleteKey = in.longs();

    List<Brand> brands = new ArrayList<>(brandOffset.length);
    for (int i = 0; i < brandOffset.length; i++) {
      String label =
          new String(brandBytes, brandOffset[i], brandLength[i], StandardCharsets.US_ASCII);
      brands.add(new Brand(i, label, ranks[i], tiers[i]));
    }
    return new BrandIndex(
        new Watchlist(brands, listId, fileSha256),
        new ContainmentIndex(brandBytes, brandOffset, brandLength, distinctLengths, table, base),
        new DeleteKeyIndex(
            new BrandBytes(brandBytes, brandOffset, brandLength),
            deleteTable,
            postingStart,
            postings,
            deleteKey[0],
            deleteKey[1]),
        new TrancoFilter(key[0], key[1], fingerprints));
  }

  /** Checks magic number, version and checksum, and leaves the channel at its start. */
  private static void check(FileChannel in, Path p) throws IOException {
    long size = in.size();
    if (size < 8) {
      throw new IndexCorruptException(Reason.TRUNCATED, p + " has " + size + " bytes");
    }
    if (intAt(in, 0) != MAGIC) {
      throw new IndexCorruptException(Reason.BAD_MAGIC, p + " is not an index file");
    }
    int version = intAt(in, 4);
    if (version != VERSION) {
      throw new IndexCorruptException(
          Reason.BAD_VERSION,
          p + " has version " + version + ", not " + VERSION + "; build it again");
    }
    long crcAt = size - TRAILER;
    if (crcAt < HEADER || crc(in, crcAt) != intAt(in, crcAt)) {
      // A wrong checksum alone does not tell a cut file from a changed one; the end does.
      if (crcAt < HEADER || (intAt(in, crcAt - 4) != END && !sectionsFill(in, crcAt))) {
        throw new IndexCorruptException(Reason.TRUNCATED, p + " ends early");
      }
      throw new IndexCorruptException(Reason.BAD_CRC, p + " has a wrong checksum");
    }
    in.position(0);
  }

  /** Whether all sections are there and end exactly at the checksum, as in a complete file. */
  private static boolean sectionsFill(FileChannel in, long end) throws IOException {
    long at = HEADER;
    for (int i = 0; i < SECTIONS; i++) {
      if (at + 4 > end) {
        return false;
      }
      int length = intAt(in, at);
      if (length < 0) {
        return false;
      }
      at += 4L + length;
    }
    return at == end;
  }

  private static int intAt(FileChannel in, long position) throws IOException {
    ByteBuffer b = ByteBuffer.allocate(4);
    while (b.hasRemaining()) {
      if (in.read(b, position + b.position()) < 0) {
        throw new EOFException("the file became shorter while it was read");
      }
    }
    return b.getInt(0);
  }

  /** The checksum of the first {@code length} bytes. */
  private static int crc(FileChannel in, long length) throws IOException {
    CRC32C crc = new CRC32C();
    ByteBuffer piece = ByteBuffer.allocate(PIECE);
    in.position(0);
    for (long left = length; left > 0; left -= piece.limit()) {
      piece.clear().limit((int) Math.min(left, PIECE));
      while (piece.hasRemaining()) {
        if (in.read(piece) < 0) {
          throw new EOFException("the file became shorter while it was read");
        }
      }
      crc.update(piece.flip());
    }
    return (int) crc.getValue();
  }

  /** Writes numbers piece by piece and adds up their checksum. */
  private static final class Writer {
    private final FileChannel out;
    private final ByteBuffer piece = ByteBuffer.allocate(PIECE);
    private final CRC32C crc = new CRC32C();

    Writer(FileChannel out) {
      this.out = out;
    }

    void putInt(int v) throws IOException {
      if (piece.remaining() < 4) {
        flush();
      }
      piece.putInt(v);
    }

    void putLong(long v) throws IOException {
      if (piece.remaining() < 8) {
        flush();
      }
      piece.putLong(v);
    }

    void put(byte[] a) throws IOException {
      for (int from = 0; from < a.length; ) {
        if (!piece.hasRemaining()) {
          flush();
        }
        int count = Math.min(piece.remaining(), a.length - from);
        piece.put(a, from, count);
        from += count;
      }
    }

    void section(byte[] a) throws IOException {
      putInt(a.length);
      put(a);
    }

    void section(int[] a) throws IOException {
      putInt(Math.multiplyExact(a.length, 4));
      for (int v : a) {
        putInt(v);
      }
    }

    void section(long[] a) throws IOException {
      putInt(Math.multiplyExact(a.length, 8));
      for (long v : a) {
        putLong(v);
      }
    }

    /** Writes the rest and the checksum. */
    void finish() throws IOException {
      flush();
      piece.putInt((int) crc.getValue());
      flush();
    }

    private void flush() throws IOException {
      piece.flip();
      crc.update(piece.duplicate());
      while (piece.hasRemaining()) {
        out.write(piece);
      }
      piece.clear();
    }
  }

  /** Reads what {@link Writer} wrote, straight into arrays of the right size. */
  private static final class Reader {
    private final FileChannel in;
    private final Path file;
    private final ByteBuffer piece = ByteBuffer.allocate(PIECE).limit(0);

    Reader(FileChannel in, Path file) {
      this.in = in;
      this.file = file;
    }

    /** Makes at least {@code bytes} (at most 8) available in the buffer. */
    private void need(int bytes) throws IOException {
      if (piece.remaining() >= bytes) {
        return;
      }
      piece.compact();
      while (piece.position() < bytes) {
        if (in.read(piece) < 0) {
          throw new IndexCorruptException(Reason.TRUNCATED, file + " ends early");
        }
      }
      piece.flip();
    }

    void skip(int bytes) throws IOException {
      for (int i = 0; i < bytes; i++) {
        need(1);
        piece.get();
      }
    }

    long getLong() throws IOException {
      need(8);
      return piece.getLong();
    }

    private int sectionLength() throws IOException {
      need(4);
      return piece.getInt();
    }

    byte[] bytes() throws IOException {
      byte[] a = new byte[sectionLength()];
      for (int from = 0; from < a.length; ) {
        need(1);
        int count = Math.min(piece.remaining(), a.length - from);
        piece.get(a, from, count);
        from += count;
      }
      return a;
    }

    int[] ints() throws IOException {
      int[] a = new int[sectionLength() / 4];
      for (int i = 0; i < a.length; i++) {
        need(4);
        a[i] = piece.getInt();
      }
      return a;
    }

    long[] longs() throws IOException {
      long[] a = new long[sectionLength() / 8];
      for (int i = 0; i < a.length; i++) {
        a[i] = getLong();
      }
      return a;
    }
  }
}
