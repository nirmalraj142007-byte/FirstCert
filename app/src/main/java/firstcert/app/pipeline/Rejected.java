package firstcert.app.pipeline;

import firstcert.ct.MalformedEntryException;

/** {@code count} malformed entries, starting at log index {@code entryIndex}. */
record Rejected(String log, long entryIndex, int count, MalformedEntryException.Reason reason) {}
