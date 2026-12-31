package firstcert.app.pipeline;

import firstcert.app.coord.Lease;
import firstcert.app.coord.LeaseRepository;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Runs the rest of a work unit through the pipeline into the database. */
public final class UnitRunner {
  private static final Logger LOG = LoggerFactory.getLogger(UnitRunner.class);

  private final Pipeline pipeline;
  private final LeaseRepository leases;

  public UnitRunner(Pipeline pipeline, LeaseRepository leases) {
    this.pipeline = pipeline;
    this.leases = leases;
  }

  /** For a unit without an expiry, which nobody can take away. */
  public RunStats run(TileSource src, LogInfo log, Lease unit) {
    return run(src, log, unit, new CompletableFuture<>(), () -> false, () -> {});
  }

  /**
   * Processes the unit from its {@code doneUpto} on; the last commit marks it as done. Logs one
   * line for a finished unit.
   *
   * @param lost completing it stops the run
   * @param draining when it becomes true, the run ends after the tiles that are in work, and the
   *     unit may not be finished
   * @param committed called after every commit
   * @return totals of this run, without what was done before; alerts count every match, of which
   *     the database keeps the best one per certificate, brand and domain if it reaches the score
   *     floor
   * @throws PipelineException if the run failed; the unit keeps the progress it has made
   */
  public RunStats run(
      TileSource src,
      LogInfo log,
      Lease unit,
      CompletableFuture<Void> lost,
      BooleanSupplier draining,
      Runnable committed) {
    MDC.put("job", Long.toString(unit.jobId()));
    MDC.put("unit", Long.toString(unit.unitId()));
    MDC.put("epoch", Long.toString(unit.epoch()));
    JdbcAlertSink sink = new JdbcAlertSink(leases, unit, pipeline.scoreFloor(), committed);
    RunStats stats =
        pipeline.run(
            src,
            log,
            unit.doneUpto() / TileClient.FULL_WIDTH,
            unit.endIdx() / TileClient.FULL_WIDTH,
            sink,
            lost,
            draining);
    if (isWhole(stats, unit)) {
      LOG.atInfo()
          .addKeyValue("log", log.name())
          .addKeyValue("entries", stats.entries())
          .addKeyValue("rejected", stats.rejected())
          .addKeyValue("bytes", stats.bytes())
          .addKeyValue("millis", stats.millis())
          .addKeyValue("p99_batch_millis", sink.p99BatchMillis())
          .log("unit done");
    }
    // Not after a failure: whoever logs the exception needs the context.
    clearContext();
    return stats;
  }

  /** Whether the run of a unit reached its end. */
  public static boolean isWhole(RunStats stats, Lease unit) {
    return stats.entries() + stats.rejected() == unit.endIdx() - unit.doneUpto();
  }

  /** Removes what {@link #run} put into the logging context. */
  public static void clearContext() {
    MDC.remove("job");
    MDC.remove("unit");
    MDC.remove("epoch");
  }
}
