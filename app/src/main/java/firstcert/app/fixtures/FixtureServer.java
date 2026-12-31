package firstcert.app.fixtures;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import firstcert.app.fixtures.SavedLog.Saved;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Serves saved logs under {@code /<log name>/} with the bytes, Content-Type and Content-Encoding of
 * the real ones. {@code /stats} tells how many tiles have been asked for: the only way to see what
 * a killed worker fetched, since it logs nothing for the units it did not finish. {@code /healthz}
 * answers 200.
 */
public final class FixtureServer implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(FixtureServer.class);
  private static final Pattern LOG_FILE = Pattern.compile("/([a-z0-9][a-z0-9_-]*)/(.+)");
  private static final String TILE_TYPE = "application/octet-stream";
  private static final String TEXT_TYPE = "text/plain; charset=utf-8";

  private final Path dir;
  private final HttpServer server;
  private final ExecutorService executor;

  private final LongAdder dataTileRequests = new LongAdder();
  private final LongAdder notFound = new LongAdder();

  private FixtureServer(Path dir, HttpServer server, ExecutorService executor) {
    this.dir = dir;
    this.server = server;
    this.executor = executor;
  }

  /**
   * Listens on all interfaces.
   *
   * @param dir holds one directory for each log, as {@link SavedLog} writes them
   * @param port 0 for any free one
   */
  public static FixtureServer start(Path dir, int port) {
    HttpServer http;
    try {
      http = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot listen on port " + port, e);
    }
    ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    FixtureServer server = new FixtureServer(dir, http, executor);
    http.createContext("/", server::handle);
    http.setExecutor(executor);
    http.start();
    LOG.info("serving {} on port {}", dir, server.port());
    return server;
  }

  /** The port that is listened on. */
  public int port() {
    return server.getAddress().getPort();
  }

  /** Requests for data tiles so far, whether or not the client waited for the answer. */
  public long dataTileRequests() {
    return dataTileRequests.sum();
  }

  /** Requests answered with 404 so far. */
  public long notFound() {
    return notFound.sum();
  }

  private void handle(HttpExchange x) {
    try (x) {
      String path = x.getRequestURI().getRawPath();
      if (!x.getRequestMethod().equals("GET")) {
        x.getResponseHeaders().set("Allow", "GET");
        text(x, 405, "method not allowed\n");
      } else if (path.equals("/healthz")) {
        text(x, 200, "ok\n");
      } else if (path.equals("/stats")) {
        text(
            x,
            200,
            "data_tile_requests " + dataTileRequests() + "\nnot_found " + notFound() + "\n");
      } else {
        file(x, path);
      }
    } catch (IOException e) {
      // Almost always a client that went away, for example because it was killed.
      LOG.info("cannot answer {}: {}", x.getRequestURI().getRawPath(), e.toString());
    }
  }

  private void file(HttpExchange x, String path) throws IOException {
    Matcher m = LOG_FILE.matcher(path);
    // Only paths that a log can have, so nothing outside the directory can be named.
    if (!m.matches() || !SavedLog.isLogPath(m.group(2))) {
      missing(x);
      return;
    }
    String name = m.group(2);
    if (name.startsWith("tile/data/")) {
      dataTileRequests.increment();
    }
    Optional<Saved> found = new SavedLog(dir.resolve(m.group(1))).read(name);
    if (found.isEmpty()) {
      missing(x);
      return;
    }
    if (found.get().gzip()) {
      x.getResponseHeaders().set("Content-Encoding", "gzip");
    }
    send(x, 200, name.startsWith("tile/") ? TILE_TYPE : TEXT_TYPE, found.get().raw());
  }

  private void missing(HttpExchange x) throws IOException {
    notFound.increment();
    LOG.warn("not found: {}", x.getRequestURI().getRawPath());
    text(x, 404, "not found\n");
  }

  private static void text(HttpExchange x, int status, String body) throws IOException {
    send(x, status, TEXT_TYPE, body.getBytes(StandardCharsets.UTF_8));
  }

  private static void send(HttpExchange x, int status, String type, byte[] body)
      throws IOException {
    x.getResponseHeaders().set("Content-Type", type);
    // For the JDK server a length of 0 means "unknown", -1 means "no body".
    x.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    try (OutputStream out = x.getResponseBody()) {
      out.write(body);
    }
  }

  /** Stops accepting requests and gives running ones two seconds. */
  @Override
  public void close() {
    server.stop(2);
    executor.shutdown();
  }
}
