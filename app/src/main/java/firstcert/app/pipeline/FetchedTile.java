package firstcert.app.pipeline;

import firstcert.ct.LeafDecoder.DecodedTile;
import java.util.List;

/** A tile on its way from the fetchers to the workers. */
record FetchedTile(String log, long tileIndex, DecodedTile tile) {
  /** Tells one worker that no more tiles follow. */
  static final FetchedTile END = new FetchedTile("", -1, new DecodedTile(List.of(), List.of()));

  boolean isEnd() {
    return tileIndex < 0;
  }
}
