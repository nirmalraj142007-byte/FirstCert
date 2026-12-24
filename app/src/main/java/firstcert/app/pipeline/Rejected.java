package firstcert.app.pipeline;

import firstcert.ct.MalformedEntryException;

/**
 * Malformed entries.
 *
 * @param entryIndex log index of the first one
 * @param count how many in a row; a framing error loses the whole rest of a tile
 * @param detail for people; may contain text from the certificate
 */
public record Rejected(
    String log, long entryIndex, int count, MalformedEntryException.Reason reason, String detail) {}
