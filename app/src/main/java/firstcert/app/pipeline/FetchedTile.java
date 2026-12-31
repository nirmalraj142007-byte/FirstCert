package firstcert.app.pipeline;

import firstcert.ct.LeafDecoder.DecodedTile;

/** A tile on its way from the fetchers to the matching threads. */
record FetchedTile(String log, long tileIndex, DecodedTile tile) {}
