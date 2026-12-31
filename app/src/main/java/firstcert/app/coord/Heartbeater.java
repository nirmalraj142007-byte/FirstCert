package firstcert.app.coord;

import firstcert.app.coord.LeaseRepository.Beat;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Keeps the leases of this process alive, all with one statement, and says when one is lost: at
 * once if another worker has claimed the unit, or when no heartbeat has succeeded for four fifths
 * of a lease (8 of 10 s) by this machine's monotonic clock. A failed heartbeat alone is not a loss,
 * the next one may succeed.
 *
 * <p>A unit without a commit for two minutes is given up in the same way: heartbeats would keep a
 * unit that is stuck for ever, and no other worker could take it.
 *
 * <p>A second thread watches the time, so a heartbeat that hangs cannot hide the loss. All of this
 * only saves work: a process that was suspended may learn of the loss too late, and then the epoch
 * check of {@link LeaseRepository#commit} protects the data.
 */
public final class Heartbeater implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(Heartbeater.class);

  private static final long WATCH_MILLIS = 100;

  /** How long a unit may go without a commit. */
  private static final Duration STUCK = Duration.ofMinutes(2);

  /** A lease that is kept alive until it is closed or lost. */
  public final class Held implements AutoCloseable {
    private final Lease lease;
    private final Runnable onLost;

    /** When the last successful heartbeat, or the claim, was sent. */
    private volatile long aliveNanos;

    /** When the last commit, or the claim, was made. */
    private volatile long committedNanos;

    private Held(Lease lease, long claimedNanos, Runnable onLost) {
      this.lease = lease;
      this.aliveNanos = claimedNanos;
      this.committedNanos = claimedNanos;
      this.onLost = onLost;
    }

    /** Says that the unit makes progress. */
    public void committed() {
      committedNanos = System.nanoTime();
    }

    /**
     * Ends the heartbeats; waits for one that is running, so that it cannot undo a release. The
     * lease itself stays until it expires or is released.
     */
    @Override
    public void close() {
      held.remove(this);
      beating.lock();
      try {
        // Nothing to do: a heartbeat that comes later sees that this lease is no longer held.
      } finally {
        beating.unlock();
      }
    }
  }

  private final LeaseRepository leases;
  private final long limitNanos;
  private final long stuckNanos;
  private final Set<Held> held = ConcurrentHashMap.newKeySet();

  /** Held while a heartbeat runs, so that none can follow {@link Held#close}. */
  private final ReentrantLock beating = new ReentrantLock();

  private final ScheduledExecutorService threads =
      Executors.newScheduledThreadPool(2, Thread.ofVirtual().name("fc-heartbeat-", 0).factory());

  /**
   * @param leases on a database connection that nothing else uses ({@link
   *     firstcert.app.db.Db#openForHeartbeats}), so that commits cannot hold heartbeats up
   * @param interval time between heartbeats
   */
  public Heartbeater(LeaseRepository leases, Duration interval) {
    this(leases, interval, STUCK);
  }

  /**
   * @param stuck how long a unit may go without a commit
   */
  Heartbeater(LeaseRepository leases, Duration interval, Duration stuck) {
    Duration limit = leases.duration().multipliedBy(4).dividedBy(5);
    if (!interval.isPositive() || interval.compareTo(limit) >= 0) {
      throw new IllegalArgumentException(
          "heartbeats every " + interval + " cannot keep a lease of " + leases.duration());
    }
    this.leases = leases;
    this.limitNanos = limit.toNanos();
    this.stuckNanos = stuck.toNanos();
    var _ =
        threads.scheduleAtFixedRate(
            this::beat, interval.toNanos(), interval.toNanos(), TimeUnit.NANOSECONDS);
    var _ =
        threads.scheduleWithFixedDelay(
            () -> held.forEach(this::watch), WATCH_MILLIS, WATCH_MILLIS, TimeUnit.MILLISECONDS);
  }

  /**
   * Keeps a lease alive from now on.
   *
   * @param claimedNanos {@link System#nanoTime} from before the claim
   * @param onLost called at most once, on a thread of this class, and not after {@link Held#close}
   *     has returned unless it was running already; must be quick
   */
  public Held hold(Lease lease, long claimedNanos, Runnable onLost) {
    Held h = new Held(lease, claimedNanos, onLost);
    held.add(h);
    return h;
  }

  private void beat() {
    beating.lock();
    try {
      List<Held> now = List.copyOf(held);
      if (now.isEmpty()) {
        return;
      }
      long sent = System.nanoTime();
      List<Beat> beats;
      try {
        beats = leases.heartbeat(now.stream().map(h -> h.lease).toList());
      } catch (RuntimeException e) {
        describe(now.getFirst().lease);
        LOG.warn("heartbeat of {} units failed", now.size(), e);
        return;
      }
      for (int i = 0; i < now.size(); i++) {
        Held h = now.get(i);
        switch (beats.get(i)) {
          case KEPT -> h.aliveNanos = sent;
          case BUSY -> {}
          case LOST -> lose(h, "another worker has claimed the unit");
        }
      }
    } finally {
      beating.unlock();
    }
  }

  private void watch(Held h) {
    long now = System.nanoTime();
    long silent = now - h.aliveNanos;
    long idle = now - h.committedNanos;
    if (silent > limitNanos) {
      lose(h, "no heartbeat for " + TimeUnit.NANOSECONDS.toMillis(silent) + " ms");
    } else if (idle > stuckNanos) {
      lose(h, "no commit for " + TimeUnit.NANOSECONDS.toMillis(idle) + " ms");
    }
  }

  private void lose(Held h, String why) {
    if (!held.remove(h)) {
      return; // closed, or the other thread was first
    }
    describe(h.lease);
    LOG.warn("lease lost: {}", why);
    try {
      h.onLost.run();
    } catch (RuntimeException e) {
      LOG.error("the callback of a lost lease failed", e);
    }
  }

  /** For the log lines of this class's own threads. */
  private static void describe(Lease l) {
    MDC.put("worker", l.owner());
    MDC.put("job", Long.toString(l.jobId()));
    MDC.put("unit", Long.toString(l.unitId()));
    MDC.put("epoch", Long.toString(l.epoch()));
  }

  /** Ends all heartbeats without calling anyone. */
  @Override
  public void close() {
    held.clear();
    threads.shutdown(); // no interrupt: it would break a database connection in use
  }
}
