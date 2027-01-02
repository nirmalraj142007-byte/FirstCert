package firstcert.app.cli;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs the heap of this process at fixed times, for the failure tests: the image has no JDK tools
 * that could ask from outside. The numbers include garbage that no collection has removed yet.
 */
final class HeapLog implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(HeapLog.class);

  private final ScheduledExecutorService thread =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("fc-heap-log").factory());

  /**
   * @param seconds between two lines; 0 for none at all
   */
  HeapLog(int seconds) {
    if (seconds > 0) {
      LOG.atInfo()
          .addKeyValue(
              "collectors",
              ManagementFactory.getGarbageCollectorMXBeans().stream()
                  .map(GarbageCollectorMXBean::getName)
                  .collect(Collectors.joining(", ")))
          .addKeyValue("processors", Runtime.getRuntime().availableProcessors())
          .log("logging the heap every {} s", seconds);
      var _ = thread.scheduleAtFixedRate(HeapLog::log, 0, seconds, TimeUnit.SECONDS);
    }
  }

  private static void log() {
    MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
    LOG.atInfo()
        .addKeyValue("heap_used_mib", heap.getUsed() >> 20)
        .addKeyValue("heap_committed_mib", heap.getCommitted() >> 20)
        .addKeyValue("heap_max_mib", heap.getMax() >> 20)
        .log("heap");
  }

  @Override
  public void close() {
    thread.shutdownNow();
  }
}
