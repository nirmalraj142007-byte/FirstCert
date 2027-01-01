package firstcert.app.coord;

import firstcert.app.db.DbException;
import firstcert.app.db.FencedCommitException;
import firstcert.app.db.JobStore;
import firstcert.app.pipeline.Pipeline;
import firstcert.app.pipeline.PipelineException;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.app.pipeline.RunStats;
import firstcert.app.pipeline.UnitRunner;
import firstcert.ct.CtFetchException;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileSource;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Works on a job, several units at a time, together with any number of other workers. All units
 * share the limits of one {@link Pipeline}. For one run.
 *
 * <p>An outage of the log does not end it while {@link firstcert.app.pipeline.LogAccess} waits: a
 * unit without progress is given up after two minutes, and the next claim goes on waiting. Nor does
 * a short outage of the database, in which units may be lost.
 */
public final class Worker {
  private static final Logger LOG = LoggerFactory.getLogger(Worker.class);

  /** How often a worker without a unit looks whether one of the others' has become free. */
  private static final Duration IDLE = Duration.ofMillis(500);

  private final UnitRunner runner;
  private final UnitScope.Kind scopes;
  private final JobStore store;
  private final LeaseRepository leases;
  private final Heartbeater heartbeater;
  private final String workerId;
  private final int maxUnits;

  private final LongAdder fencedCommits = new LongAdder();
  private final AtomicBoolean waiting = new AtomicBoolean();
  private volatile boolean stopping;

  /**
   * @param workerId for people; two workers with the same name are still kept apart
   * @param maxUnits units in work at the same time
   */
  public Worker(
      Pipeline pipeline,
      JobStore store,
      LeaseRepository leases,
      Heartbeater heartbeater,
      String workerId,
      int maxUnits) {
    if (maxUnits < 1) {
      throw new IllegalArgumentException("maxUnits must be at least 1");
    }
    this.runner = new UnitRunner(pipeline, leases);
    this.scopes = pipeline.scopes();
    this.store = store;
    this.leases = leases;
    this.heartbeater = heartbeater;
    this.workerId = workerId;
    this.maxUnits = maxUnits;
  }

  /**
   * Claims and processes units until all of the job are done, and then marks the job as finished.
   * Waits for units that others hold: they are finished there, or become free when the lease ends.
   *
   * @param logs the logs of the job by their database id
   * @return totals of what this worker committed, without units that it lost
   * @throws PipelineException if a unit failed or this thread was interrupted; every unit in work
   *     is released with the progress it has made
   */
  public RunStats run(long jobId, TileSource src, Map<Short, LogInfo> logs) {
    long start = System.nanoTime();
    Queue<RunStats> units = new ConcurrentLinkedQueue<>();
    // Platform threads: an interrupt would close the database connection of a virtual thread, and
    // then nobody would know whether its claim has succeeded.
    try (UnitScope scope = scopes.open(Thread.ofPlatform().name("fc-unit-", 0).factory())) {
      for (int i = 0; i < maxUnits; i++) {
        scope.fork(() -> {
          work(jobId, src, logs, units);
          return null;
        });
      }
      scope.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PipelineException(Reason.INTERRUPTED, "worker on job " + jobId, e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException failure) {
        throw failure;
      }
      throw new PipelineException(Reason.PROCESSING_FAILED, "job " + jobId, e.getCause());
    }
    return units.stream()
        .reduce(RunStats.NONE, RunStats::plus)
        .withMillis(Duration.ofNanos(System.nanoTime() - start).toMillis());
  }

  /**
   * Lets {@link #run} end soon: nothing more is claimed, tiles in work are finished and committed,
   * and the units are released. For any thread; also before the run.
   */
  public void stop() {
    stopping = true;
  }

  /** Commits that PostgreSQL refused, because another worker has the unit by now. */
  public long fencedCommits() {
    return fencedCommits.sum();
  }

  /** One unit after the other; {@link #maxUnits} threads do this at the same time. */
  private void work(long jobId, TileSource src, Map<Short, LogInfo> logs, Queue<RunStats> units) {
    MDC.put("worker", workerId);
    MDC.put("job", Long.toString(jobId));
    while (!stopping) {
      long beforeClaim = System.nanoTime();
      Optional<Lease> unit = leases.claim(jobId, workerId);
      if (unit.isPresent()) {
        waiting.set(false);
        units.add(process(unit.get(), beforeClaim, src, logs));
        MDC.put("job", Long.toString(jobId)); // the runner has removed it
      } else if (store.finishJob(jobId)) {
        return;
      } else {
        if (waiting.compareAndSet(false, true)) {
          LOG.info("the rest of the job is in work, looking for units that become free");
        }
        idle(jobId);
      }
    }
  }

  /** The totals are 0 if the unit was given up; whoever claims it goes on from its last commit. */
  private RunStats process(
      Lease unit, long claimedNanos, TileSource src, Map<Short, LogInfo> logs) {
    CompletableFuture<Void> lost = new CompletableFuture<>();
    RunStats stats;
    // The heartbeats end before the release below, so that none can undo it.
    try (Heartbeater.Held held = heartbeater.hold(unit, claimedNanos, () -> lost.complete(null))) {
      LogInfo log = logs.get(unit.logId());
      if (log == null) {
        throw new IllegalArgumentException("no log for " + unit);
      }
      stats = runner.run(src, log, unit, lost, () -> stopping, held::committed);
    } catch (PipelineException e) {
      if (e.getCause() instanceof FencedCommitException fenced) {
        fencedCommits.increment();
        return givenUp(fenced);
      }
      if (e.reason() == Reason.STOPPED) {
        return givenUp(e);
      }
      release(unit);
      if (stopping && e.getCause() instanceof CtFetchException) { // not waiting for the log now
        return givenUp(e);
      }
      throw e;
    } catch (RuntimeException e) {
      release(unit);
      throw e;
    }
    if (!UnitRunner.isWhole(stats, unit)) { // only when stopping
      release(unit);
    }
    return stats;
  }

  private RunStats givenUp(RuntimeException why) {
    LOG.atWarn()
        .addKeyValue("fenced_commits", fencedCommits.sum())
        .log("unit given up: {}", why.toString());
    UnitRunner.clearContext();
    return RunStats.NONE;
  }

  private void release(Lease unit) {
    // The pool gives no connection to an interrupted thread.
    boolean interrupted = Thread.interrupted();
    try {
      leases.release(unit);
    } catch (DbException e) {
      LOG.warn("unit {} not released, its lease runs out by itself", unit.unitId(), e);
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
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
