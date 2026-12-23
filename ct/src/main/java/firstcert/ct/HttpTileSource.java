package firstcert.ct;

import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;

/** Tiles from the log's monitoring URL. */
public final class HttpTileSource implements TileSource {
  private final TileClient client;

  public HttpTileSource(TileClient client) {
    this.client = client;
  }

  @Override
  public DecodedTile fetch(LogInfo log, long tileIndex, int width) {
    byte[] tile = client.fetchDataTile(log, tileIndex, width);
    return LeafDecoder.decode(tile, tileIndex * TileClient.FULL_WIDTH, width);
  }
}
