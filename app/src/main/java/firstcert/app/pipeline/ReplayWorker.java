package firstcert.app.pipeline;

import firstcert.app.coord.Heartbeater;
import firstcert.app.coord.Lease;
import firstcert.app.coord.LeaseRepository;
import firstcert.app.db.DbException;
import firstcert.app.db.FencedCommitException;
import firstcert.app.db.JobStore;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileSource;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Works on a replay job, one unit after the other, together with any number of other workers. */
public final class ReplayWorker {
  private static final Logger LOG = LoggerFactory.getLogger(ReplayWorker.class);

  /** How often a worker without a unit looks whether one of the others' has become free. */
  private static final Duration IDLE = Duration.ofMillis(500);

  private final UnitRunner runner;
  private final JobStore store;
  private final LeaseRepository leases;
  private final Heartbeater heartbeater;
  private final String workerId;

  /**
   * @param workerId for people; two workers with the same name are still kept apart
   */
  public ReplayWorker(
      Pipeline pipeline,
      JobStore store,
      LeaseRepository leases,
      Heartbeater heartbeater,
      String workerId) {
    this.runner = new UnitRunner(pipeline, leases);
    this.store = store;
    this.leases = leases;
    this.heartbeater = heartbeater;
    this.workerId = workerId;
  }

  /**
   * Claims and processes units until all of the job are done, and then marks the job as finished.
   * Waits for units that others hold: they are finished there, or become free when the lease ends.
   *
   * @param logs the logs of the job by their database id
   * @return totals of the units that this worker finished
   * @throws PipelineException if a unit failed; it is released with the progress it has made
   */
  public RunStats run(long jobId, TileSource src, Map<Short, LogInfo> logs) {
    long start = System.nanoTime();
    RunStats total = new RunStats(0, 0, 0, 0);
    MDC.put("worker", workerId);
    boolean waiting = false;
    while (true) {
      long beforeClaim = System.nanoTime();
      Optional<Lease> unit = leases.claim(jobId, workerId);
      if (unit.isPresent()) {
        waiting = false;
        Optional<RunStats> stats = process(unit.get(), beforeClaim, src, logs);
        if (stats.isPresent()) {
          total = total.plus(stats.get());
        }
      } else if (store.finishJob(jobId)) {
        MDC.remove("worker");
        return new RunStats(
            total.entries(),
            total.rejected(),
            total.alerts(),
            Duration.ofNanos(System.nanoTime() - start).toMillis());
      } else {
        if (!waiting) {
          LOG.info("other workers hold the rest of job {}, waiting", jobId);
          waiting = true;
        }
        idle(jobId);
      }
    }
  }

  /** Empty if the unit was lost; whoever has claimed it goes on from its last commit. */
  private Optional<RunStats> process(
      Lease unit, long claimedNanos, TileSource src, Map<Short, LogInfo> logs) {
    CompletableFuture<Void> lost = new CompletableFuture<>();
    try (var _ = heartbeater.hold(unit, claimedNanos, () -> lost.complete(null))) {
      LogInfo log = logs.get(unit.logId());
      if (log == null) {
        throw new IllegalArgumentException("no log for " + unit);
      }
      return Optional.of(runner.run(src, log, unit, lost));
    } catch (PipelineException e) {
      if (e.reason() == Reason.STOPPED || e.getCause() instanceof FencedCommitException) {
        Throwable reason = e.getCause() == null ? e : e.getCause();
        LOG.warn("unit {} given up: {}", unit.unitId(), reason.toString());
        UnitRunner.clearContext();
        return Optional.empty();
      }
      release(unit, e);
      throw e;
    }
  }

  private void release(Lease unit, PipelineException failure) {
    try {
      leases.release(unit);
    } catch (DbException e) {
      failure.addSuppressed(e); // the lease runs out by itself
    }
  }

  private static void idle(long jobId) {
    try {
      Thread.sleep(IDLE);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PipelineException(Reason.INTERRUPTED, "waiting for job " + jobId, e);
    }
  }
}
