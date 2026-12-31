package firstcert.app.cli;

import firstcert.app.fixtures.FixtureServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/**
 * {@code fixture-server}: serves the logs saved by {@code fixtures fetch} until the process is
 * stopped. Workers use it with {@code FC_LOG_BASE_URL}.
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
    GracefulStop.run(stop -> {
      CountDownLatch stopped = new CountDownLatch(1);
      stop.onRequest(stopped::countDown);
      FixtureServer server = FixtureServer.start(dir, port);
      try {
        stopped.await();
      } finally {
        server.close();
      }
    });
  }
}
