package firstcert.app.pipeline;

/**
 * Totals of a finished run. {@code entries + rejected} is the number of entries requested, 256 per
 * tile.
 *
 * @param entries log entries whose names were matched, without the rejected ones
 * @param rejected malformed entries
 * @param alerts alerts the sink accepted
 * @param millis wall-clock time
 */
public record RunStats(long entries, long rejected, long alerts, long millis) {
  /** Both runs together, one after the other. */
  RunStats plus(RunStats o) {
    return new RunStats(
        entries + o.entries, rejected + o.rejected, alerts + o.alerts, millis + o.millis);
  }
}
