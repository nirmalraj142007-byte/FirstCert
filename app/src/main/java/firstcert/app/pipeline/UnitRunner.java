package firstcert.app.pipeline;

import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.WorkUnit;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import org.slf4j.MDC;

/** Runs the rest of a work unit through the pipeline into the database. */
public final class UnitRunner {
  private final Pipeline pipeline;
  private final Db db;
  private final JobStore store;

  public UnitRunner(Pipeline pipeline, Db db) {
    this.pipeline = pipeline;
    this.db = db;
    this.store = new JobStore(db);
  }

  /**
   * Processes the unit from its {@code doneUpto} on and marks it as done.
   *
   * @return totals of this run, without what was done before; alerts count every match, of which
   *     the database keeps the best one per certificate, brand and domain if it reaches the score
   *     floor
   * @throws PipelineException if the run failed; the unit keeps the progress it has made
   */
  public RunStats run(TileSource src, LogInfo log, WorkUnit unit) {
    MDC.put("job", Long.toString(unit.jobId()));
    MDC.put("unit", Long.toString(unit.unitId()));
    MDC.put("epoch", Long.toString(unit.epoch()));
    RunStats stats =
        pipeline.run(
            src,
            log,
            unit.doneUpto() / TileClient.FULL_WIDTH,
            unit.endIdx() / TileClient.FULL_WIDTH,
            new JdbcAlertSink(db, unit, pipeline.scoreFloor()));
    store.finishUnit(unit);
    // Not after a failure: whoever logs the exception needs the context.
    MDC.remove("job");
    MDC.remove("unit");
    MDC.remove("epoch");
    return stats;
  }
}
