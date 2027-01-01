package firstcert.app.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/** {@code GET /api/results/<name>}: a published results file, as scripts/regen.py wrote it. */
final class ResultsHandler implements HttpHandler {
  static final String PREFIX = "/api/results/";

  private static final Set<String> NAMES =
      Set.of(
          "headline",
          "brand_curve",
          "precision_at_k",
          "coverage",
          "scaleout",
          "jmh",
          "jol",
          "predictions",
          "failure");

  private final Path dir;

  ResultsHandler(Path dir) {
    this.dir = dir;
  }

  @Override
  public void handle(HttpExchange x) throws IOException {
    if (!x.getRequestMethod().equals("GET")) {
      Responses.methodNotAllowed(x, "GET");
      return;
    }
    String name = x.getRequestURI().getPath().substring(PREFIX.length());
    Path file = dir.resolve(name + ".json");
    if (!NAMES.contains(name) || !Files.isRegularFile(file)) {
      Responses.error(x, 404, "not_found");
      return;
    }
    Responses.send(x, 200, Responses.JSON, "no-cache", Files.readAllBytes(file));
  }
}
