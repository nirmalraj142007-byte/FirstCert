package firstcert.core.match;

import firstcert.core.match.IndexCorruptException.Reason;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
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

  private IndexFile() {}

  /** Writes the index to a temporary file next to {@code p}, then moves it into place. */
  public static void write(BrandIndex i, Path p) {
    ByteBuffer data = encode(i);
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
          while (data.hasRemaining()) {
            out.write(data);
          }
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
   * Reads an index.
   *
   * @throws IndexCorruptException if the file is damaged or not an index of this version
   */
  public static BrandIndex read(Path p) {
    try {
      return decode(ByteBuffer.wrap(Files.readAllBytes(p)), p);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read index " + p, e);
    }
  }

  private static ByteBuffer encode(BrandIndex index) {
    Watchlist w = index.watchlist();
    ContainmentIndex c = index.containment();
    DeleteKeyIndex d = index.deleteKeys();
    List<ByteBuffer> sections =
        List.of(
            ByteBuffer.wrap(c.brandBytes),
            bytes(c.brandOffset),
            bytes(c.brandLength),
            bytes(c.distinctLengths),
            bytes(c.table),
            bytes(w.brands().stream().mapToInt(Brand::trancoRank).toArray()),
            bytes(w.brands().stream().mapToInt(Brand::tier).toArray()),
            ByteBuffer.wrap(w.trancoListId().getBytes(StandardCharsets.US_ASCII)),
            ByteBuffer.wrap(HexFormat.of().parseHex(w.trancoFileSha256())),
            bytes(new long[] {index.tranco().k0, index.tranco().k1}),
            bytes(index.tranco().fingerprints),
            bytes(d.table),
            bytes(d.postingStart),
            bytes(d.postings),
            bytes(new long[] {d.k0, d.k1}),
            ByteBuffer.allocate(4).putInt(0, END));
    long size = HEADER + TRAILER;
    for (ByteBuffer s : sections) {
      size += 4 + s.remaining();
    }
    ByteBuffer out = ByteBuffer.allocate(Math.toIntExact(size));
    out.putInt(MAGIC).putInt(VERSION).put(w.sha256()).putLong(c.base());
    for (ByteBuffer s : sections) {
      out.putInt(s.remaining()).put(s);
    }
    out.putInt(crc(out, out.position()));
    return out.flip();
  }

  private static BrandIndex decode(ByteBuffer in, Path p) {
    if (in.remaining() < 8) {
      throw new IndexCorruptException(Reason.TRUNCATED, p + " has " + in.remaining() + " bytes");
    }
    if (in.getInt() != MAGIC) {
      throw new IndexCorruptException(Reason.BAD_MAGIC, p + " is not an index file");
    }
    int version = in.getInt();
    if (version != VERSION) {
      throw new IndexCorruptException(
          Reason.BAD_VERSION,
          p + " has version " + version + ", not " + VERSION + "; build it again");
    }
    int crcAt = in.limit() - TRAILER;
    if (crcAt < HEADER || crc(in, crcAt) != in.getInt(crcAt)) {
      // A wrong checksum alone does not tell a cut file from a changed one; the end does.
      if (crcAt < HEADER || (in.getInt(crcAt - 4) != END && !sectionsFill(in, crcAt))) {
        throw new IndexCorruptException(Reason.TRUNCATED, p + " ends early");
      }
      throw new IndexCorruptException(Reason.BAD_CRC, p + " has a wrong checksum");
    }

    in.limit(crcAt).position(8 + SHA_BYTES);
    final long base = in.getLong();
    byte[] brandBytes = array(section(in));
    int[] brandOffset = ints(section(in));
    int[] brandLength = ints(section(in));
    int[] distinctLengths = ints(section(in));
    long[] table = longs(section(in));
    int[] ranks = ints(section(in));
    int[] tiers = ints(section(in));
    String listId = new String(array(section(in)), StandardCharsets.US_ASCII);
    String fileSha256 = HexFormat.of().formatHex(array(section(in)));
    long[] key = longs(section(in));
    long[] fingerprints = longs(section(in));
    long[] deleteTable = longs(section(in));
    int[] postingStart = ints(section(in));
    int[] postings = ints(section(in));
    long[] deleteKey = longs(section(in));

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

  /** Whether all sections are there and end exactly at the checksum, as in a complete file. */
  private static boolean sectionsFill(ByteBuffer in, int end) {
    long at = HEADER;
    for (int i = 0; i < SECTIONS; i++) {
      if (at + 4 > end) {
        return false;
      }
      int length = in.getInt((int) at);
      if (length < 0) {
        return false;
      }
      at += 4L + length;
    }
    return at == end;
  }

  private static ByteBuffer section(ByteBuffer in) {
    int length = in.getInt();
    ByteBuffer s = in.slice(in.position(), length);
    in.position(in.position() + length);
    return s;
  }

  private static int crc(ByteBuffer data, int length) {
    CRC32C crc = new CRC32C();
    crc.update(data.slice(0, length));
    return (int) crc.getValue();
  }

  private static ByteBuffer bytes(int[] values) {
    ByteBuffer b = ByteBuffer.allocate(Math.multiplyExact(values.length, 4));
    b.asIntBuffer().put(values);
    return b;
  }

  private static ByteBuffer bytes(long[] values) {
    ByteBuffer b = ByteBuffer.allocate(Math.multiplyExact(values.length, 8));
    b.asLongBuffer().put(values);
    return b;
  }

  private static byte[] array(ByteBuffer b) {
    byte[] a = new byte[b.remaining()];
    b.get(a);
    return a;
  }

  private static int[] ints(ByteBuffer b) {
    int[] a = new int[b.remaining() / 4];
    b.asIntBuffer().get(a);
    return a;
  }

  private static long[] longs(ByteBuffer b) {
    long[] a = new long[b.remaining() / 8];
    b.asLongBuffer().get(a);
    return a;
  }
}
