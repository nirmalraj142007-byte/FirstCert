package firstcert.app.pipeline;

import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Kind;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.db.WorkUnit;
import firstcert.app.pipeline.PipelineException.Reason;
import firstcert.ct.Checkpoint;
import firstcert.ct.CtFetchException;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.MalformedCheckpointException;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.time.Duration;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Follows a log from its current checkpoint on. Every five seconds it reads the checkpoint, and the
 * full tiles that are new since the last one become one work unit.
 *
 * <p>A log that is briefly unavailable does not end the run: the unit continues from its stored
 * progress at the next checkpoint.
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
   */
  public record Summary(long jobId, int units, long entries) {}

  private final UnitRunner runner;
  private final JobStore store;
  private final TileSource source;
  private final Function<LogInfo, Checkpoint> checkpoints;
  private final LogInfo log;
  private final Provenance provenance;
  private final Ticker ticker;

  /**
   * @param checkpoints fetches the current checkpoint of a log
   * @param provenance stored with the job
   */
  public LiveTail(
      Pipeline pipeline,
      Db db,
      TileSource source,
      Function<LogInfo, Checkpoint> checkpoints,
      LogInfo log,
      Provenance provenance) {
    this(pipeline, db, source, checkpoints, log, provenance, Ticker.SYSTEM);
  }

  LiveTail(
      Pipeline pipeline,
      Db db,
      TileSource source,
      Function<LogInfo, Checkpoint> checkpoints,
      LogInfo log,
      Provenance provenance,
      Ticker ticker) {
    this.runner = new UnitRunner(pipeline, db);
    this.store = new JobStore(db);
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
    run.requireComplete();
    store.finishJob(run.jobId);
    return new Summary(run.jobId, run.units, run.entries);
  }

  /** The state of one {@link LiveTail#run}. */
  private final class Run {
    final long jobId;
    final short logId;
    int units;
    long entries;

    /** The first tile after the last unit; -1 before the first checkpoint. */
    private long nextTile = -1;

    /** The unit in work and why it is not done yet. */
    private @Nullable WorkUnit unit;

    private @Nullable RuntimeException lastFailure;

    Run(long jobId, short logId) {
      this.jobId = jobId;
      this.logId = logId;
    }

    void poll() {
      if (unit == null) {
        unit = newUnit();
      }
      WorkUnit u = unit;
      if (u == null) {
        return;
      }
      try {
        RunStats stats = runner.run(source, log, u);
        LOG.info("unit {} done: {}", u.unitId(), stats);
      } catch (PipelineException e) {
        if (!isTemporary(e)) {
          throw e;
        }
        LOG.warn("unit {} is not done, trying again: {}", u.unitId(), String.valueOf(e.getCause()));
        lastFailure = e;
        unit = store.openUnit(jobId, logId, u.startIdx(), u.endIdx()); // with its progress
        return;
      }
      nextTile = u.endIdx() / TileClient.FULL_WIDTH;
      units++;
      entries += u.endIdx() - u.startIdx();
      unit = null;
    }

    private @Nullable WorkUnit newUnit() {
      long fullTiles;
      try {
        fullTiles = checkpoints.apply(log).treeSize() / TileClient.FULL_WIDTH;
      } catch (CtFetchException | MalformedCheckpointException e) {
        LOG.warn("no checkpoint of {}: {}", log.name(), e.getMessage());
        lastFailure = e;
        return null;
      }
      if (nextTile < 0) {
        nextTile = fullTiles; // the tail starts here, not at entry 0
      }
      if (fullTiles < nextTile) {
        LOG.warn("the checkpoint of {} went back to {} full tiles", log.name(), fullTiles);
      }
      return fullTiles <= nextTile
          ? null
          : store.openUnit(
              jobId, logId, nextTile * TileClient.FULL_WIDTH, fullTiles * TileClient.FULL_WIDTH);
    }

    /** The log is overloaded, or a cache does not have the newest tile yet. */
    private static boolean isTemporary(PipelineException e) {
      return e.getCause() instanceof CtFetchException c
          && (c.reason() == CtFetchException.Reason.UNAVAILABLE
              || c.reason() == CtFetchException.Reason.NOT_FOUND);
    }

    void requireComplete() {
      if (nextTile < 0 || unit != null) {
        throw new PipelineException(
            Reason.FETCH_FAILED,
            unit == null
                ? "no checkpoint of " + log.name()
                : "unit " + unit.unitId() + " of " + log.name() + " is not done",
            lastFailure);
      }
    }
  }
}
