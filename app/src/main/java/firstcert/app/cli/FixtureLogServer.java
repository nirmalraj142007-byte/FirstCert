package firstcert.app.cli;

import firstcert.app.fixtures.Faults;
import firstcert.app.fixtures.FixtureServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/**
 * {@code fixture-server}: serves the logs saved by {@code fixtures fetch} until the process is
 * stopped. Workers use it with {@code FC_LOG_BASE_URL}.
 *
 * <p>For failure tests: {@code --replace <dir>} serves the files of this directory (as {@code
 * fixtures corrupt} writes it) instead of the saved ones; {@code --fail-rate}, {@code
 * --latency-ms}, {@code --outage-after}, {@code --outage-for} and {@code --seed} are the {@link
 * Faults}.
 */
final class FixtureLogServer {
  private FixtureLogServer() {}

  static void run(List<String> args) {
    Args a = Args.parse(args, Set.of());
    Path dir = Path.of(a.required("dir"));
    int port = a.integer("port", 8081);
    if (!Files.isDirectory(dir)) {
      throw new Args.UsageException("--dir is not a directory: " + dir);
    }
    if (port < 0 || port > 65535) {
      throw new Args.UsageException("--port must be in [0, 65535], got " + port);
    }
    String replace = a.get("replace");
    Path replaced = replace == null ? null : Path.of(replace);
    if (replaced != null && !Files.isDirectory(replaced)) {
      throw new Args.UsageException("--replace is not a directory: " + replaced);
    }
    Faults faults = faults(a);
    GracefulStop.run(stop -> {
      CountDownLatch stopped = new CountDownLatch(1);
      stop.onRequest(stopped::countDown);
      FixtureServer server = FixtureServer.start(dir, replaced, port, faults);
      try {
        stopped.await();
      } finally {
        server.close();
      }
    });
  }

  private static Faults faults(Args a) {
    try {
      return new Faults(
          Double.parseDouble(a.get("fail-rate", "0")),
          Duration.ofMillis(a.index("latency-ms", 0)),
          Duration.ofSeconds(a.index("outage-after", 0)),
          Duration.ofSeconds(a.index("outage-for", 0)),
          a.index("seed", 1));
    } catch (NumberFormatException e) {
      throw new Args.UsageException("--fail-rate must be a number, got " + a.get("fail-rate"));
    } catch (IllegalArgumentException e) {
      throw new Args.UsageException(String.valueOf(e.getMessage()));
    }
  }
}
