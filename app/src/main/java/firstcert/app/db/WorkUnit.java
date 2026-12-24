package firstcert.app.db;

/**
 * A range of log entries, as this process holds it.
 *
 * @param startIdx first entry
 * @param endIdx one past the last entry
 * @param doneUpto the next entry to process when the unit was read
 * @param owner who holds the unit
 * @param epoch the lease epoch under which this process may commit
 */
public record WorkUnit(
    long unitId,
    long jobId,
    short logId,
    long startIdx,
    long endIdx,
    long doneUpto,
    String owner,
    long epoch) {}
