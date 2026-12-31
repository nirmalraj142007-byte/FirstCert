package firstcert.app.pipeline;

/**
 * Totals of a finished run. {@code entries + rejected} is the number of entries requested, 256 per
 * tile, or fewer if the run was drained.
 *
 * @param entries log entries whose names were matched, without the rejected ones
 * @param rejected malformed entries
 * @param alerts alerts the sink accepted
 * @param bytes size of the tiles, uncompressed
 * @param millis wall-clock time
 */
public record RunStats(long entries, long rejected, long alerts, long bytes, long millis) {
  public static final RunStats NONE = new RunStats(0, 0, 0, 0, 0);

  /** Both runs together, one after the other. */
  public RunStats plus(RunStats o) {
    return new RunStats(
        entries + o.entries,
        rejected + o.rejected,
        alerts + o.alerts,
        bytes + o.bytes,
        millis + o.millis);
  }

  /** The same totals with another time. */
  public RunStats withMillis(long millis) {
    return new RunStats(entries, rejected, alerts, bytes, millis);
  }
}
