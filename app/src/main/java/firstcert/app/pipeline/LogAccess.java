package firstcert.app.pipeline;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import firstcert.app.pipeline.CircuitBreaker.Permit;
import firstcert.ct.CtFetchException;
import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.ForbiddenException;
import firstcert.ct.LogFiles;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.LogUnavailableException;
import firstcert.ct.TileClient;
import firstcert.ct.TileNotFoundException;
import firstcert.ct.TilePath;
import firstcert.ct.TileSource;
import firstcert.ct.VerifiedCheckpoint;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The only place that asks a log again. Everything that reads from a log over the network goes
 * through one of these: data tiles, hash tiles and checkpoints. ({@code logs growth} does not: it
 * never asks again, but counts what failed.)
 *
 * <ul>
 *   <li>A request that fails is repeated by {@link RetryPolicy}, at most 8 times.
 *   <li>If the log answers nobody any more, its {@link CircuitBreaker} opens and all requests wait.
 *       Waiting uses up no attempt, and neither do 8 failures of one caller while nobody else got
 *       an answer either: then it is the log that is broken, not the tile.
 *   <li>After 10 minutes without any answer the outage is reported with {@link Reason#OUTAGE}.
 *   <li>Retry-After is a pause for every request to this log.
 * </ul>
 *
 * <p>403 is a refusal, and repeated, for a file that the signed tree must have; otherwise the file
 * does not exist. Thread-safe; logs do not influence each other.
 */
public final class LogAccess {
  private static final Logger LOG = LoggerFactory.getLogger(LogAccess.class);

  /** How long a log may give no answer. Measured to the start of the last request that failed. */
  static final Duration PATIENCE = Duration.ofMinutes(10);

  /** How soon a waiting thread sees that the log is back or that it shall stop. */
  private static final Duration LOOK = Duration.ofMillis(250);

  /** {@link ThreadLocalRandom} for an object that several threads use. */
  static final RandomGenerator THREAD_LOCAL_RANDOM = () -> ThreadLocalRandom.current().nextLong();

  /** The waiting times, shorter in tests. */
  record Times(Duration open, Duration patience) {
    static final Times NORMAL = new Times(CircuitBreaker.OPEN_FOR, PATIENCE);
  }

  private final LogFiles files;
  private final Ticker ticker;
  private final RandomGenerator random;
  private final MeterRegistry metrics;
  private final Times times;
  private final Map<String, Gate> gates = new ConcurrentHashMap<>();
  private volatile boolean stopping;

  /**
   * @param files the files of the logs as they come over the network, without any new attempts
   */
  public LogAccess(LogFiles files) {
    this(files, Ticker.SYSTEM, THREAD_LOCAL_RANDOM, Metrics.PROCESS, Times.NORMAL);
  }

  LogAccess(
      LogFiles files, Ticker ticker, RandomGenerator random, MeterRegistry metrics, Times times) {
    this.files = files;
    this.ticker = ticker;
    this.random = random;
    this.metrics = metrics;
    this.times = times;
  }

  /** The same tiles, asked for again when that makes sense. */
  public TileSource tiles(TileSource source) {
    return (log, tile, width) ->
        call(log, TileClient.dataTilePath(tile, width), () -> source.fetch(log, tile, width));
  }

  /** Checkpoints and hash tiles, asked for again when that makes sense. */
  public LogFiles files() {
    return new LogFiles() {
      @Override
      public byte[] read(LogInfo log, String path) {
        return call(log, path, () -> files.read(log, path));
      }

      @Override
      public VerifiedCheckpoint checkpoint(LogInfo log) {
        VerifiedCheckpoint c = LogFiles.super.checkpoint(log);
        gate(log).sawTree(c.treeSize());
        return c;
      }
    };
  }

  /**
   * Ends all waiting, now and later: a request that would have to wait or to be repeated fails
   * instead. For a process that is told to stop.
   */
  public void stopWaiting() {
    stopping = true;
  }

  /**
   * Sends a request for a file, again and again if need be.
   *
   * @throws CtFetchException the last failure, if it cannot go away or the log answers others; with
   *     {@link Reason#OUTAGE} if it answers nobody
   */
  public <T> T call(LogInfo log, String path, Supplier<T> request) {
    Gate gate = gate(log);
    while (true) {
      long answers = gate.answers();
      try {
        return gate.policy.call(
            () -> attempt(gate, log, path, request),
            e -> e instanceof CtFetchException c && isTemporary(c) && !stopping);
      } catch (CtFetchException e) {
        // A body that is wrong every time is an answer, even if of no use.
        if (e.reason() != Reason.UNAVAILABLE
            || stopping
            || Thread.currentThread().isInterrupted()
            || gate.answers() != answers) {
          throw e;
        }
      }
    }
  }

  private static boolean isTemporary(CtFetchException e) {
    return e.reason() == Reason.UNAVAILABLE || e.reason() == Reason.BAD_BODY;
  }

  private <T> T attempt(Gate gate, LogInfo log, String path, Supplier<T> request) {
    Permit permit = admit(gate, log);
    boolean reported = false;
    try {
      long sent = ticker.nanoTime();
      CtFetchException failure;
      try {
        T result = request.get();
        gate.answered(permit);
        reported = true;
        return result;
      } catch (ForbiddenException e) {
        failure = meaning(gate, log, path, e);
      } catch (CtFetchException e) {
        failure = e;
      }
      // An interrupted request looks like a log that does not answer.
      if (!Thread.currentThread().isInterrupted()) {
        reported = true;
        if (isTemporary(failure)) {
          gate.failed(permit, sent, failure);
        } else {
          gate.answered(permit);
        }
      }
      throw failure;
    } finally {
      if (!reported) {
        gate.breaker.abandoned(permit);
      }
    }
  }

  /** Waits until a request to the log may be sent. */
  private Permit admit(Gate gate, LogInfo log) {
    try {
      // A request that need not wait is also sent while stopping: it ends a tile in work.
      do {
        long pause = gate.pauseUntil();
        if (pause - ticker.nanoTime() > 0) {
          sleepUntil(pause);
          continue;
        }
        Optional<Permit> permit = gate.breaker.tryAcquire();
        if (permit.isPresent()) {
          return permit.get();
        }
        sleepUntil(ticker.nanoTime() + LOOK.toNanos());
      } while (!stopping);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CtFetchException(Reason.UNAVAILABLE, "interrupted, waiting for " + log.name(), e);
    }
    throw new CtFetchException(Reason.UNAVAILABLE, "told to stop, not asking " + log.name());
  }

  /** Returns early when told to stop. */
  private void sleepUntil(long nanos) throws InterruptedException {
    for (long now = ticker.nanoTime(); nanos - now > 0 && !stopping; now = ticker.nanoTime()) {
      ticker.sleepUntil(now + Math.min(nanos - now, LOOK.toNanos()));
    }
  }

  /** What 403 stands for; reads a new checkpoint if the known tree does not settle it. */
  private CtFetchException meaning(Gate gate, LogInfo log, String path, ForbiddenException e) {
    Optional<TilePath> tile = TilePath.parse(path);
    if (tile.isPresent()) {
      boolean known =
          tile.get().width() == TileClient.FULL_WIDTH && tile.get().mustExist(gate.treeSize());
      if (!known) {
        try {
          gate.sawTree(files.checkpoint(log).treeSize());
        } catch (CtFetchException noCheckpoint) {
          e.addSuppressed(noCheckpoint);
          return refused(e);
        }
        if (!tile.get().mustExist(gate.treeSize())) {
          return new TileNotFoundException(
              path + " of " + log.name() + ", 403 outside the tree of " + gate.treeSize());
        }
      }
    }
    return refused(e);
  }

  private static CtFetchException refused(ForbiddenException e) {
    return new LogUnavailableException(403, e.retryAfter(), "refused", e);
  }

  private Gate gate(LogInfo log) {
    return gates.computeIfAbsent(log.name(), Gate::new);
  }

  /** What is known about one log. */
  private final class Gate {
    private final String name;
    private final CircuitBreaker breaker;
    private final RetryPolicy policy;

    /** No request before this time. */
    @GuardedBy("this")
    private long pauseUntil = ticker.nanoTime();

    @GuardedBy("this")
    private long answers;

    /** Requests that failed since the last answer, and when the first of them did. */
    @GuardedBy("this")
    private long failures;

    @GuardedBy("this")
    private long downSince;

    @GuardedBy("this")
    private long lastFailure;

    /** The largest signed tree that was seen. */
    @GuardedBy("this")
    private long treeSize;

    Gate(String name) {
      this.name = name;
      this.breaker = new CircuitBreaker(ticker, times.open(), Metrics.breakerOpened(metrics, name));
      Ticker stoppable =
          new Ticker() {
            @Override
            public long nanoTime() {
              return ticker.nanoTime();
            }

            @Override
            public void sleepUntil(long nanoTime) throws InterruptedException {
              LogAccess.this.sleepUntil(nanoTime);
            }
          };
      this.policy = new RetryPolicy(stoppable, random, Metrics.retries(metrics, name));
    }

    synchronized long pauseUntil() {
      return pauseUntil;
    }

    synchronized long answers() {
      return answers;
    }

    synchronized long treeSize() {
      return treeSize;
    }

    synchronized void sawTree(long size) {
      treeSize = Math.max(treeSize, size);
    }

    void answered(Permit permit) {
      breaker.success(permit);
      synchronized (this) {
        if (failures >= CircuitBreaker.FAILURES) {
          LOG.info("{} answers again after {}", name, sinceDown(ticker.nanoTime()));
        }
        answers++;
        failures = 0;
      }
    }

    /**
     * @param sent when the request was sent: one from before the end of the outage may fail long
     *     after it
     */
    void failed(Permit permit, long sent, CtFetchException e) {
      breaker.failure(permit);
      long now = ticker.nanoTime();
      synchronized (this) {
        // If nobody asked for a long time, nobody knows whether the log was down in between.
        long quiet = now - Math.max(lastFailure, pauseUntil);
        if (failures > 0 && quiet > times.patience().toNanos() / 2) {
          failures = 0;
        }
        if (failures++ == 0) {
          downSince = now;
        }
        lastFailure = now;
        if (failures == CircuitBreaker.FAILURES) {
          LOG.warn("{} does not answer, waiting for it: {}", name, e.getMessage());
        }
        long pause = now + RetryPolicy.retryAfter(e).toNanos();
        pauseUntil = pause - pauseUntil > 0 ? pause : pauseUntil;
        if (sent - downSince >= times.patience().toNanos()) {
          throw new CtFetchException(
              Reason.OUTAGE,
              name + " has answered none of " + failures + " requests in " + sinceDown(now),
              e);
        }
      }
    }

    @GuardedBy("this")
    private Duration sinceDown(long now) {
      return Duration.ofSeconds(Duration.ofNanos(now - downSince).toSeconds());
    }
  }
}
