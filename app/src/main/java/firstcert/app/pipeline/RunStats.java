package firstcert.app.pipeline;

/**
 * Totals of a finished run.
 *
 * @param entries log entries read, including rejected ones
 * @param rejected entries that could not be decoded
 * @param alerts alerts the sink accepted
 * @param millis wall-clock time
 */
public record RunStats(long entries, long rejected, long alerts, long millis) {}
