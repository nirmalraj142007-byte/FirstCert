package firstcert.app.pipeline;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** The counters of this process. Nothing serves them yet; the worker logs them at its end. */
public final class Metrics {
  public static final MeterRegistry PROCESS = new SimpleMeterRegistry();

  private Metrics() {}

  /** Requests and transactions that were tried again. */
  static Counter retries(MeterRegistry registry, String target) {
    return registry.counter("retries", "target", target);
  }

  static Counter breakerOpened(MeterRegistry registry, String log) {
    return registry.counter("breaker_open_total", "log", log);
  }

  /** The sum over all tags of a counter of {@link #PROCESS}. */
  public static long total(String name) {
    return (long) PROCESS.find(name).counters().stream().mapToDouble(Counter::count).sum();
  }
}
