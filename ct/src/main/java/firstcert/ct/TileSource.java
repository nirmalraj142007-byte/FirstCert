package firstcert.ct;

import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;

/** Where data tiles come from. Implementations are safe for use by several threads. */
public interface TileSource {
  /**
   * Fetches and decodes one data tile. Decoded plus rejected entries are exactly {@code width}: a
   * framing error rejects all remaining entries of the tile.
   *
   * @param width number of entries, 1 to 256; 256 means a full tile
   * @throws TileEntryCountException if the tile holds more or fewer entries than {@code width}
   * @throws CtFetchException if the tile cannot be fetched; malformed content does not throw but is
   *     listed in {@link DecodedTile#rejected}
   */
  DecodedTile fetch(LogInfo log, long tileIndex, int width);
}
