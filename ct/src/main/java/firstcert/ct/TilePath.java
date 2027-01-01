package firstcert.ct;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The path of a tile, taken apart: {@code tile/<level or data>/<index>[.p/<width>]}.
 *
 * @param level of a hash tile; 0 for a data tile, which covers the same entries
 * @param width hashes or entries in it, 256 for a full tile
 */
public record TilePath(int level, long index, int width) {
  private static final Pattern PATH =
      Pattern.compile("tile/(data|[0-9]{1,2})/((?:x[0-9]{3}/){0,5}[0-9]{3})(?:\\.p/([0-9]{1,3}))?");

  /** Empty if it is not the path of a tile. */
  public static Optional<TilePath> parse(String path) {
    Matcher m = PATH.matcher(path);
    if (!m.matches()) {
      return Optional.empty();
    }
    return Optional.of(
        new TilePath(
            m.group(1).equals("data") ? 0 : Integer.parseInt(m.group(1)),
            Long.parseLong(m.group(2).replaceAll("[x/]", "")),
            m.group(3) == null ? TileClient.FULL_WIDTH : Integer.parseInt(m.group(3))));
  }

  /**
   * Whether a log with a signed tree of this size must have the tile. Not if the tree does not
   * reach its end. A partial tile is also not certain once the full one exists, because then the
   * log may delete it.
   */
  public boolean mustExist(long treeSize) {
    return end(width) <= treeSize
        && (width == TileClient.FULL_WIDTH || end(TileClient.FULL_WIDTH) > treeSize);
  }

  /** The size of the smallest tree that has the first {@code hashes} hashes of this tile. */
  private long end(int hashes) {
    try {
      long end = Math.addExact(Math.multiplyExact(index, (long) TileClient.FULL_WIDTH), hashes);
      for (int i = 0; i < level; i++) {
        end = Math.multiplyExact(end, (long) TileClient.FULL_WIDTH);
      }
      return end;
    } catch (ArithmeticException e) {
      return Long.MAX_VALUE;
    }
  }
}
