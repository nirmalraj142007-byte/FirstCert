package firstcert.app.fixtures;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.ct.MalformedEntryException.Reason;
import firstcert.ct.TileClient;
import firstcert.ct.TileClient.Body;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/**
 * Data tiles that are broken on purpose, for tests of malformed input. What a reader must reject
 * follows from how a tile was broken and is never taken from the decoder.
 */
public final class DamagedTiles {
  /** The name of the file that says what must be rejected. */
  public static final String EXPECTED = "expected.json";

  /** More than a tile may have, so the entry cannot end inside it. */
  private static final int HUGE = 0xFF_FFFF;

  private static final int HASH_BYTES = 32;

  private static final ObjectMapper JSON =
      new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  private DamagedTiles() {}

  /** A way to break a tile. */
  public enum Damage {
    /** The last entry ends in the middle; only it is lost. */
    TRUNCATED_LAST_ENTRY(Reason.TRUNCATED, 1),
    /** An entry claims to have far more than 64 KiB, so nobody knows where the next one begins. */
    LENGTH_OVER_64_KIB(Reason.OVERSIZED, 3),
    /** The framing is right, but one certificate is no DER; only it is lost. */
    BROKEN_DER(Reason.BAD_DER, 6);

    private final Reason reason;
    private final int code;

    Damage(Reason reason, int code) {
      this.reason = reason;
      this.code = code;
    }
  }

  /**
   * A broken tile.
   *
   * @param firstRejected the position in the tile of the first entry that must be rejected
   * @param rejected how many must be, from that one on
   */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  public record Damaged(byte[] tile, int firstRejected, int rejected) {}

  /** Where an entry begins, and where the length field of its certificate is. */
  private record Entry(int start, int certLength) {}

  /** Breaks a copy of a well-formed tile; not the last entry, but the one in the middle. */
  public static Damaged damage(byte[] tile, Damage how) {
    List<Entry> entries = entries(tile);
    int n = entries.size();
    Entry middle = entries.get(n / 2);
    byte[] broken = tile.clone();
    return switch (how) {
      case TRUNCATED_LAST_ENTRY -> {
        int start = entries.getLast().start();
        yield new Damaged(Arrays.copyOf(tile, start + (tile.length - start) / 2), n - 1, 1);
      }
      case LENGTH_OVER_64_KIB -> {
        putUint24(broken, middle.certLength(), HUGE);
        yield new Damaged(broken, n / 2, n - n / 2);
      }
      case BROKEN_DER -> {
        // The second byte of DER is a length; this says that its length has 8 bytes.
        broken[middle.certLength() + 4] = (byte) 0x88;
        yield new Damaged(broken, n / 2, 1);
      }
    };
  }

  /** Reads only the framing (static-ct-api TileLeaf). */
  private static List<Entry> entries(byte[] tile) {
    List<Entry> entries = new ArrayList<>();
    ByteBuffer b = ByteBuffer.wrap(tile);
    try {
      while (b.hasRemaining()) {
        final int start = b.position();
        b.getLong(); // timestamp
        boolean precert = b.getShort() == 1;
        skip(b, precert ? HASH_BYTES : 0);
        entries.add(new Entry(start, b.position()));
        skip(b, uint24(b));
        skip(b, Short.toUnsignedInt(b.getShort())); // extensions
        skip(b, precert ? uint24(b) : 0);
        skip(b, Short.toUnsignedInt(b.getShort())); // chain
      }
    } catch (BufferUnderflowException | IllegalArgumentException e) {
      throw new IllegalArgumentException("the tile is broken already", e);
    }
    if (entries.size() < 2) {
      throw new IllegalArgumentException("a tile with fewer than 2 entries");
    }
    return entries;
  }

  private static void skip(ByteBuffer b, int bytes) {
    b.position(b.position() + bytes);
  }

  private static int uint24(ByteBuffer b) {
    return Byte.toUnsignedInt(b.get()) << 16 | Short.toUnsignedInt(b.getShort());
  }

  private static void putUint24(byte[] b, int at, int value) {
    b[at] = (byte) (value >> 16);
    b[at + 1] = (byte) (value >> 8);
    b[at + 2] = (byte) value;
  }

  /**
   * Breaks three saved tiles of a log, each in another way, and writes them as {@link SavedLog}
   * does, to {@code <out>/<log name>/}, with {@link #EXPECTED} beside them. The saved tiles stay as
   * they are.
   *
   * @param tiles numbers of full tiles, one for each {@link Damage}, in this order
   */
  public static void write(SavedLog from, List<Long> tiles, Path out) throws IOException {
    Damage[] kinds = Damage.values();
    if (tiles.size() != kinds.length || tiles.stream().distinct().count() != kinds.length) {
      throw new IllegalArgumentException(
          "needs " + kinds.length + " different tiles, got " + tiles);
    }
    String name = String.valueOf(from.dir().toAbsolutePath().normalize().getFileName());
    SavedLog to = new SavedLog(out.resolve(name));
    ObjectNode doc = JSON.createObjectNode().put("log", name);
    ArrayNode list = doc.putArray("tiles");
    int rejected = 0;
    for (int i = 0; i < kinds.length; i++) {
      long tile = tiles.get(i);
      String path = TileClient.dataTilePath(tile, TileClient.FULL_WIDTH);
      byte[] content =
          from.content(path).orElseThrow(() -> new IllegalArgumentException("no " + path));
      Damaged d = damage(content, kinds[i]);
      to.write(path, new Body(gzip(d.tile()), true, d.tile()));
      list.addObject()
          .put("tile", tile)
          .put("damage", kinds[i].name())
          .put("first_rejected_entry", tile * TileClient.FULL_WIDTH + d.firstRejected())
          .put("rejected", d.rejected())
          .put("reason", kinds[i].reason.name())
          .put("reason_code", kinds[i].code);
      rejected += d.rejected();
    }
    Files.write(out.resolve(EXPECTED), JSON.writeValueAsBytes(doc.put("rejected", rejected)));
  }

  private static byte[] gzip(byte[] content) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(content);
    }
    return out.toByteArray();
  }
}
