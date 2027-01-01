package firstcert.app.pipeline;

import java.time.Duration;

/**
 * The clock of everything that waits; replaced in tests. Never goes back, unlike the time of day.
 */
public interface Ticker {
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
