package firstcert.app.pipeline;

import firstcert.app.coord.Lease;
import firstcert.app.coord.LeaseRepository;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Kind;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.ct.CtFetchException;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.MalformedCheckpointException;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import firstcert.ct.VerifiedCheckpoint;
import java.time.Duration;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Follows a log from its current checkpoint on. Every five seconds it reads the checkpoint, and the
 * full tiles that are new since the last one become one work unit.
 *
 * <p>For a single node: the units have no expiry, so no other worker ever claims them.
 *
 * <p>A log that is briefly unavailable does not end the run: the unit continues from its stored
 * progress at the next checkpoint. Every poll logs how far the tail is behind.
 */
public final class LiveTail {
  static final Duration POLL = Duration.ofSeconds(5);

  private static final Logger LOG = LoggerFactory.getLogger(LiveTail.class);

  /** Time for the poll loop; replaced in tests. */
  interface Ticker {
    long nanoTime();

    /** Returns at once if the time has passed. */
    void sleepUntil(long nanoTime) throws InterruptedException;

    Ticker SYSTEM =
        new Ticker() {
          @Override
          public long nanoTime() {
            return System.nanoTime();
          }

          @Override
          public void sleepUntil(long nanoTime) throws InterruptedException {
            Thread.sleep(Duration.ofNanos(Math.max(0, nanoTime - System.nanoTime())));
          }
        };
  }

  /**
   * What a run did.
   *
   * @param units work units, all of them done
   * @param entries entries in these units, matched or rejected
   * @param firstTreeSize tree size at the start
   * @param lastTreeSize tree size at the end, read again after the last unit
   * @param savedUpto one past the last saved entry
   * @param lag entries in full tiles at the end that are not saved
   * @param maxLag the largest lag that any checkpoint showed. A cache in front of the log can hold
   *     checkpoints back, so new tiles arrive in bursts and this is normally above 0
   */
  public record Summary(
      long jobId,
      int units,
      long entries,
      long firstTreeSize,
      long lastTreeSize,
      long savedUpto,
      long lag,
      long maxLag) {}

  private final UnitRunner runner;
  private final JobStore store;
  private final LeaseRepository leases;
  private final TileSource source;
  private final Function<LogInfo, VerifiedCheckpoint> checkpoints;
  private final LogInfo log;
  private final Provenance provenance;
  private final Ticker ticker;

  /**
   * @param checkpoints fetches and verifies the current checkpoint of a log
   * @param provenance stored with the job
   */
  public LiveTail(
      Pipeline pipeline,
      JobStore store,
      LeaseRepository leases,
      TileSource source,
      Function<LogInfo, VerifiedCheckpoint> checkpoints,
      LogInfo log,
      Provenance provenance) {
    this(pipeline, store, leases, source, checkpoints, log, provenance, Ticker.SYSTEM);
  }

  LiveTail(
      Pipeline pipeline,
      JobStore store,
      LeaseRepository leases,
      TileSource source,
      Function<LogInfo, VerifiedCheckpoint> checkpoints,
      LogInfo log,
      Provenance provenance,
      Ticker ticker) {
    this.runner = new UnitRunner(pipeline, leases);
    this.store = store;
    this.leases = leases;
    this.source = source;
    this.checkpoints = checkpoints;
    this.log = log;
    this.provenance = provenance;
    this.ticker = ticker;
  }

  /**
   * Follows the log for {@code d}, in a new 'live' job. A unit that is running by then is finished
   * first.
   *
   * @throws PipelineException if a unit failed for good, or is still unfinished at the end
   * @throws firstcert.ct.CheckpointInvalidException if the log has not signed a checkpoint
   */
  public Summary run(Duration d) {
    Run run = new Run(store.createJob(Kind.LIVE, provenance), store.logId(log));
    LOG.info("following {} as job {}", log.name(), run.jobId);
    long poll = ticker.nanoTime();
    long end = poll + d.toNanos();
    try {
      while (poll - end <= 0) {
        ticker.sleepUntil(poll);
        run.poll();
        // After a slow poll go on from now, instead of catching up on the missed ones.
        poll = Math.max(poll + POLL.toNanos(), ticker.nanoTime());
      }
      ticker.sleepUntil(end);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PipelineException(Reason.INTERRUPTED, "tail of " + log.name(), e);
    }
    Summary summary = run.finish();
    if (!store.finishJob(run.jobId)) {
      throw new IllegalStateException("job " + run.jobId + " has units that are not done");
    }
    return summary;
  }

  /** The state of one {@link LiveTail#run}. */
  private final class Run {
    final long jobId;
    final short logId;

    private int units;
    private long entries;

    /** Tree size of the first and of the newest checkpoint; -1 before the first one. */
    private long firstTreeSize = -1;

    private long treeSize = -1;

    /** The next entry to save. The first checkpoint sets it: the tail starts there, not at 0. */
    private long savedUpto;

    private long maxLag;

    /** The unit in work and why it is not done yet. */
    private @Nullable Lease unit;

    private @Nullable RuntimeException lastFailure;

    Run(long jobId, short logId) {
      this.jobId = jobId;
      this.logId = logId;
    }

    /** One past the last entry of the last full tile. */
    private long fullUpto() {
      return treeSize - treeSize % TileClient.FULL_WIDTH;
    }

    /** Entries in full tiles that are not saved. */
    private long lag() {
      return Math.max(0, fullUpto() - savedUpto);
    }

    /**
     * Everything this poll finds is processed before it returns, so the lag that shows whether the
     * tail keeps up is the one found here, before the work: it grows when the work takes longer
     * than the log needs to add the same number of entries.
     */
    void poll() {
      readCheckpoint();
      if (firstTreeSize < 0) {
        return;
      }
      long found = lag();
      maxLag = Math.max(maxLag, found);
      long start = ticker.nanoTime();
      work();
      LOG.info(
          "poll of {}: lag={} lag_after={} tree_size={} saved_upto={} millis={}",
          log.name(),
          found,
          lag(),
          treeSize,
          savedUpto,
          Duration.ofNanos(ticker.nanoTime() - start).toMillis());
    }

    private void work() {
      Lease u = unit;
      if (u == null) {
        if (lag() == 0) {
          return;
        }
        u = leases.openLocal(jobId, logId, savedUpto, fullUpto());
        unit = u;
      }
      try {
        runner.run(source, log, u);
      } catch (PipelineException e) {
        if (!isTemporary(e)) {
          throw e;
        }
        LOG.warn("unit {} is not done, trying again: {}", u.unitId(), String.valueOf(e.getCause()));
        lastFailure = e;
        Lease rest = leases.openLocal(jobId, logId, u.startIdx(), u.endIdx());
        unit = rest;
        savedUpto = rest.doneUpto();
        return;
      }
      savedUpto = u.endIdx();
      units++;
      entries += u.endIdx() - u.startIdx();
      unit = null;
    }

    /**
     * Keeps the largest tree size: a cache may still serve an older checkpoint. A bad signature
     * ends the tail, however it is bad.
     */
    private void readCheckpoint() {
      VerifiedCheckpoint checkpoint;
      try {
        checkpoint = checkpoints.apply(log);
      } catch (CtFetchException | MalformedCheckpointException e) {
        if (e instanceof MalformedCheckpointException m
            && m.reason() == MalformedCheckpointException.Reason.SIGNATURE) {
          throw e;
        }
        LOG.warn("no checkpoint of {}, the lag may be higher: {}", log.name(), e.getMessage());
        lastFailure = e;
        return;
      }
      store.saveCheckpoint(logId, checkpoint);
      long size = checkpoint.treeSize();
      if (size < treeSize) {
        LOG.warn("the checkpoint of {} went back from {} to {}", log.name(), treeSize, size);
      }
      treeSize = Math.max(treeSize, size);
      if (firstTreeSize < 0) {
        firstTreeSize = treeSize;
        savedUpto = fullUpto();
      }
    }

    /** The log is overloaded, or a cache does not have the newest tile yet. */
    private static boolean isTemporary(PipelineException e) {
      return e.getCause() instanceof CtFetchException c
          && (c.reason() == CtFetchException.Reason.UNAVAILABLE
              || c.reason() == CtFetchException.Reason.NOT_FOUND);
    }

    /** Compares the progress with a new checkpoint, not with the one just worked off. */
    Summary finish() {
      readCheckpoint();
      if (firstTreeSize < 0) {
        throw new PipelineException(
            Reason.FETCH_FAILED, "no checkpoint of " + log.name(), lastFailure);
      }
      maxLag = Math.max(maxLag, lag());
      if (unit != null) {
        throw new PipelineException(
            Reason.FETCH_FAILED,
            "unit " + unit.unitId() + " of " + log.name() + " is not done, lag " + lag(),
            lastFailure);
      }
      return new Summary(jobId, units, entries, firstTreeSize, treeSize, savedUpto, lag(), maxLag);
    }
  }
}
