package firstcert.app.pipeline;

import firstcert.app.coord.Lease;
import firstcert.app.coord.LeaseRepository;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.util.concurrent.CompletableFuture;
import org.slf4j.MDC;

/** Runs the rest of a work unit through the pipeline into the database. */
public final class UnitRunner {
  private final Pipeline pipeline;
  private final LeaseRepository leases;

  public UnitRunner(Pipeline pipeline, LeaseRepository leases) {
    this.pipeline = pipeline;
    this.leases = leases;
  }

  /** {@link #run(TileSource, LogInfo, Lease, CompletableFuture)} for a unit without an expiry. */
  public RunStats run(TileSource src, LogInfo log, Lease unit) {
    return run(src, log, unit, new CompletableFuture<>());
  }

  /**
   * Processes the unit from its {@code doneUpto} on; the last commit marks it as done.
   *
   * @param lost completing it stops the run
   * @return totals of this run, without what was done before; alerts count every match, of which
   *     the database keeps the best one per certificate, brand and domain if it reaches the score
   *     floor
   * @throws PipelineException if the run failed; the unit keeps the progress it has made
   */
  public RunStats run(TileSource src, LogInfo log, Lease unit, CompletableFuture<Void> lost) {
    MDC.put("job", Long.toString(unit.jobId()));
    MDC.put("unit", Long.toString(unit.unitId()));
    MDC.put("epoch", Long.toString(unit.epoch()));
    RunStats stats =
        pipeline.run(
            src,
            log,
            unit.doneUpto() / TileClient.FULL_WIDTH,
            unit.endIdx() / TileClient.FULL_WIDTH,
            new JdbcAlertSink(leases, unit, pipeline.scoreFloor()),
            lost);
    // Not after a failure: whoever logs the exception needs the context.
    clearContext();
    return stats;
  }

  /** Removes what {@link #run} put into the logging context. */
  static void clearContext() {
    MDC.remove("job");
    MDC.remove("unit");
    MDC.remove("epoch");
  }
}
