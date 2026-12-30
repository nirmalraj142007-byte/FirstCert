package firstcert.app.coord;

/**
 * A work unit as one worker holds it.
 *
 * @param startIdx first entry
 * @param endIdx one past the last entry
 * @param doneUpto the next entry to process when the unit was claimed
 * @param epoch goes up by one with every claim; only the newest epoch may commit
 * @param owner the worker that holds the unit
 */
public record Lease(
    long unitId,
    long jobId,
    short logId,
    long startIdx,
    long endIdx,
    long doneUpto,
    long epoch,
    String owner) {}
