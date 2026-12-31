package firstcert.ct;

import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;
import java.net.URI;
import java.util.function.UnaryOperator;

/** Tiles from the log's monitoring URL, or from a server that has a copy of them. */
public final class HttpTileSource implements TileSource {
  private final TileClient client;
  private final UnaryOperator<LogInfo> server;

  public HttpTileSource(TileClient client) {
    this(client, UnaryOperator.identity());
  }

  private HttpTileSource(TileClient client, UnaryOperator<LogInfo> server) {
    this.client = client;
    this.server = server;
  }

  /**
   * Tiles of every log from {@code <base>/<log name>/} instead of the log's own server.
   *
   * @param base ends with a slash
   */
  public static HttpTileSource at(TileClient client, URI base) {
    if (!base.toString().endsWith("/")) {
      throw new IllegalArgumentException("not a base URL, it must end with a slash: " + base);
    }
    return new HttpTileSource(client, log -> log.readFrom(base.resolve(log.name() + "/")));
  }

  @Override
  public DecodedTile fetch(LogInfo log, long tileIndex, int width) {
    byte[] tile = client.fetchDataTile(server.apply(log), tileIndex, width);
    return LeafDecoder.decodeTile(tile, log.name(), tileIndex, width);
  }
}
