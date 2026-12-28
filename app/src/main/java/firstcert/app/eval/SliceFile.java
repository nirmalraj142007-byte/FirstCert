package firstcert.app.eval;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Entries of one log in a gzip file: a header with the log and its tiles, the entries, and an end
 * record with their number. A file without the end record is not complete and cannot be read.
 */
public final class SliceFile {
  private static final int MAGIC = 0x4643534c; // FCSL
  private static final int VERSION = 1;
  private static final int HASH_BYTES = 32;
  private static final int MAX_NAMES = 1_000;
  private static final int MAX_NAME_BYTES = 1 << 20;
  private static final byte ENTRY = 1;
  private static final byte END = 0;

  private SliceFile() {}

  /**
   * What the end record says.
   *
   * @param entries number of entries in the file
   * @param rejected entries of the same tiles that could not be read
   */
  public record Totals(long entries, long rejected) {}

  /** Writes one file. {@link #finish} must be called before {@link #close}. */
  public static final class Writer implements Closeable {
    private final DataOutputStream out;
    private long entries;

    /**
     * Writes the header.
     *
     * @param firstTile first tile of the file
     * @param tiles number of tiles
     */
    public Writer(OutputStream target, String log, long firstTile, int tiles) throws IOException {
      out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(target), 1 << 16));
      out.writeInt(MAGIC);
      out.writeInt(VERSION);
      out.writeUTF(log);
      out.writeLong(firstTile);
      out.writeInt(tiles);
    }

    public void write(SliceEntry e) throws IOException {
      if (e.leafHash().length != HASH_BYTES) {
        throw new IllegalArgumentException("leaf hash of " + e.leafHash().length + " bytes");
      }
      out.writeByte(ENTRY);
      out.writeLong(e.index());
      out.writeLong(e.timeMillis());
      out.write(e.leafHash());
      out.writeInt(e.names().size());
      for (String name : e.names()) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
      }
      entries++;
    }

    public void finish(long rejected) throws IOException {
      out.writeByte(END);
      out.writeLong(entries);
      out.writeLong(rejected);
    }

    @Override
    public void close() throws IOException {
      out.close();
    }
  }

  /**
   * Gives every entry of a file to {@code entries}.
   *
   * @throws IOException if the file is damaged or belongs to another log
   */
  public static Totals read(Path file, String log, Consumer<SliceEntry> entries)
      throws IOException {
    try (DataInputStream in =
        new DataInputStream(
            new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file)), 1 << 16))) {
      check(in.readInt() == MAGIC && in.readInt() == VERSION, file, "not a slice file");
      check(in.readUTF().equals(log), file, "belongs to another log");
      in.readLong(); // first tile
      in.readInt(); // tiles
      long count = 0;
      for (byte kind = in.readByte(); kind != END; kind = in.readByte()) {
        check(kind == ENTRY, file, "bad record");
        entries.accept(entry(in, file));
        count++;
      }
      Totals totals = new Totals(in.readLong(), in.readLong());
      check(totals.entries() == count, file, "wrong number of entries");
      check(in.read() == -1, file, "data after the end"); // also makes gzip check its CRC
      return totals;
    }
  }

  private static SliceEntry entry(DataInputStream in, Path file) throws IOException {
    long index = in.readLong();
    long time = in.readLong();
    byte[] hash = new byte[HASH_BYTES];
    in.readFully(hash);
    int count = in.readInt();
    check(count >= 0 && count <= MAX_NAMES, file, "bad number of names");
    List<String> names = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int length = in.readInt();
      check(length >= 0 && length <= MAX_NAME_BYTES, file, "bad name length");
      byte[] bytes = new byte[length];
      in.readFully(bytes);
      names.add(new String(bytes, StandardCharsets.UTF_8));
    }
    return new SliceEntry(index, time, hash, names);
  }

  private static void check(boolean ok, Path file, String message) throws IOException {
    if (!ok) {
      throw new IOException(file + ": " + message);
    }
  }
}
