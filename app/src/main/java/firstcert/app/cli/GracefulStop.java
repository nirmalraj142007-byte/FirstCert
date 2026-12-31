package firstcert.app.cli;

import firstcert.app.pipeline.PipelineException;
import firstcert.app.pipeline.PipelineException.Reason;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lets a command end in order when the process gets SIGTERM, as from {@code docker stop}: it is
 * asked to stop, interrupted after 20 seconds, and the exit code is 0 once it has ended. Without
 * this the exit code would be 143, and the leases of a worker would have to run out.
 */
final class GracefulStop {
  private static final Logger LOG = LoggerFactory.getLogger(GracefulStop.class);

  private static final Duration WAIT = Duration.ofSeconds(20);

  /** With {@link #WAIT} less than the 30 seconds that Compose waits. */
  private static final Duration WAIT_AFTER_INTERRUPT = Duration.ofSeconds(5);

  /** A command that can be stopped. */
  interface Command {
    void run(GracefulStop stop) throws InterruptedException;
  }

  private final Thread command = Thread.currentThread();
  private final CountDownLatch ended = new CountDownLatch(1);
  private volatile Runnable request = () -> {};
  private volatile boolean stopping;
  private volatile boolean failed;

  private GracefulStop() {}

  /** Runs the command, which ends normally or because the process is told to stop. */
  static void run(Command c) {
    GracefulStop stop = new GracefulStop();
    Thread hook = new Thread(stop::shutDown, "fc-shutdown");
    Runtime.getRuntime().addShutdownHook(hook);
    try {
      c.run(stop);
    } catch (InterruptedException e) {
      stop.interrupted(e);
    } catch (PipelineException e) {
      if (e.reason() != Reason.INTERRUPTED) {
        stop.failed(e);
      } else {
        stop.interrupted(e);
      }
    } catch (RuntimeException e) {
      stop.failed(e);
    } finally {
      stop.ended.countDown();
      try {
        Runtime.getRuntime().removeShutdownHook(hook);
      } catch (IllegalStateException e) {
        // The process is ending: the hook decides on the exit code.
      }
    }
  }

  private void interrupted(Exception e) {
    if (!stopping) {
      throw new IllegalStateException("interrupted", e);
    }
  }

  /** While the process is ending nobody else would log the failure. */
  private void failed(RuntimeException e) {
    if (!stopping) {
      throw e;
    }
    failed = true;
    LOG.error("failed while stopping", e);
  }

  /** What asks the command to end soon. Called at once if the process has been told already. */
  void onRequest(Runnable r) {
    request = r;
    if (stopping) {
      r.run();
    }
  }

  private void shutDown() {
    stopping = true;
    request.run();
    boolean inTime = false;
    try {
      inTime = ended.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
      if (!inTime) {
        LOG.warn("not ended after {} s, interrupting", WAIT.toSeconds());
        command.interrupt();
        inTime = ended.await(WAIT_AFTER_INTERRUPT.toMillis(), TimeUnit.MILLISECONDS);
      }
    } catch (InterruptedException e) {
      LOG.warn("interrupted while stopping", e);
    }
    int code = inTime && !failed ? 0 : 1;
    LOG.info("stopped, exit code {}", code);
    // The only way to choose the exit code after a signal.
    Runtime.getRuntime().halt(code);
  }
}
