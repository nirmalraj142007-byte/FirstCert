package firstcert.ct;

/** A tile parses to its end but does not hold the number of entries that was asked for. */
public final class TileEntryCountException extends CtFetchException {
  private static final long serialVersionUID = 1L;

  private final String log;
  private final long tileIndex;
  private final int expected;
  private final long actual;

  TileEntryCountException(String log, long tileIndex, int expected, long actual) {
    super(
        Reason.WRONG_ENTRY_COUNT,
        "tile " + tileIndex + " of " + log + " has " + actual + " entries, expected " + expected);
    this.log = log;
    this.tileIndex = tileIndex;
    this.expected = expected;
    this.actual = actual;
  }

  public String log() {
    return log;
  }

  public long tileIndex() {
    return tileIndex;
  }

  public int expected() {
    return expected;
  }

  /** Decoded plus rejected entries. */
  public long actual() {
    return actual;
  }
}
