package firstcert.ct;

import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogList.LogInfo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * Saved tiles, uncompressed, with the path layout of the server: {@code <root>/<log
 * name>/tile/data/<N>[.p/<W>]}.
 */
public final class FileTileSource implements TileSource {
  private final Path root;

  public FileTileSource(Path root) {
    this.root = root;
  }

  @Override
  public DecodedTile fetch(LogInfo log, long tileIndex, int width) {
    Path file = root.resolve(log.name()).resolve(TileClient.dataTilePath(tileIndex, width));
    byte[] tile;
    try (InputStream in = Files.newInputStream(file)) {
      tile = in.readNBytes(TileClient.MAX_BODY_BYTES + 1);
    } catch (NoSuchFileException e) {
      throw new TileNotFoundException(file.toString());
    } catch (IOException e) {
      throw new CtFetchException(Reason.BAD_BODY, "cannot read " + file, e);
    }
    if (tile.length > TileClient.MAX_BODY_BYTES) {
      throw new CtFetchException(
          Reason.TOO_LARGE, "over " + TileClient.MAX_BODY_BYTES + " bytes: " + file);
    }
    return LeafDecoder.decode(tile, tileIndex * TileClient.FULL_WIDTH, width);
  }
}
