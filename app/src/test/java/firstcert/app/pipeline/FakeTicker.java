package firstcert.app.pipeline;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Jumps to the time that is waited for. For one thread. */
final class FakeTicker implements Ticker {
  long now = 1_000;
  final List<Duration> sleeps = new ArrayList<>();

  @Override
  public long nanoTime() {
    return now;
  }

  @Override
  public void sleepUntil(long nanoTime) {
    sleeps.add(Duration.ofNanos(Math.max(0, nanoTime - now)));
    now = Math.max(now, nanoTime);
  }

  void pass(Duration d) {
    now += d.toNanos();
  }
}
