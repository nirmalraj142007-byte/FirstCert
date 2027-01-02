package firstcert.app.fixtures;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import firstcert.app.fixtures.SavedLog.Saved;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Serves saved logs under {@code /<log name>/} with the bytes, Content-Type and Content-Encoding of
 * the real ones. {@code /stats} tells how many tiles have been asked for: the only way to see what
 * a killed worker fetched, since it logs nothing for the units it did not finish. {@code /healthz}
 * answers 200.
 *
 * <p>For tests it can refuse or delay requests ({@link Faults}) and replace single files. Neither
 * ever touches {@code /stats} and {@code /healthz}.
 */
public final class FixtureServer implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(FixtureServer.class);
  private static final Pattern LOG_FILE = Pattern.compile("/([a-z0-9][a-z0-9_-]*)/(.+)");
  private static final String TILE_TYPE = "application/octet-stream";
  private static final String TEXT_TYPE = "text/plain; charset=utf-8";

  private final Path dir;
  private final @Nullable Path replaced;
  private final Faults faults;
  private final Random random;
  private final HttpServer server;
  private final ExecutorService executor;

  private final LongAdder dataTileRequests = new LongAdder();
  private final LongAdder dataTilesServed = new LongAdder();
  private final LongAdder dataTilesRefused = new LongAdder();
  private final LongAdder notFound = new LongAdder();

  /** When the first data tile was asked for. */
  private final AtomicReference<@Nullable Instant> firstRequest = new AtomicReference<>();

  private FixtureServer(
      Path dir,
      @Nullable Path replaced,
      Faults faults,
      HttpServer server,
      ExecutorService executor) {
    this.dir = dir;
    this.replaced = replaced;
    this.faults = faults;
    this.random = new Random(faults.seed());
    this.server = server;
    this.executor = executor;
  }

  /** {@link #start(Path, Path, int, Faults)} with the saved files only and without faults. */
  public static FixtureServer start(Path dir, int port) {
    return start(dir, null, port, Faults.NONE);
  }

  /**
   * Listens on all interfaces.
   *
   * @param dir holds one directory for each log, as {@link SavedLog} writes them
   * @param replaced a directory of the same kind; a file in it is served instead of the one in
   *     {@code dir}
   * @param port 0 for any free one
   */
  public static FixtureServer start(Path dir, @Nullable Path replaced, int port, Faults faults) {
    HttpServer http;
    try {
      http = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot listen on port " + port, e);
    }
    ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    FixtureServer server = new FixtureServer(dir, replaced, faults, http, executor);
    http.createContext("/", server::handle);
    http.setExecutor(executor);
    http.start();
    LOG.info("serving {} on port {}, replaced files: {}, {}", dir, server.port(), replaced, faults);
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

  /** Data tiles sent so far, whether or not the client waited for the answer. */
  public long dataTilesServed() {
    return dataTilesServed.sum();
  }

  /** Requests for data tiles that were refused on purpose so far. */
  public long dataTilesRefused() {
    return dataTilesRefused.sum();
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
        text(x, 200, stats());
      } else {
        file(x, path);
      }
    } catch (IOException e) {
      // Almost always a client that went away, for example because it was killed.
      LOG.info("cannot answer {}: {}", x.getRequestURI().getRawPath(), e.toString());
    }
  }

  /** One "name value" a line. The times of the outage are there once it is known when it begins. */
  private String stats() {
    StringBuilder s = new StringBuilder();
    s.append("data_tile_requests ").append(dataTileRequests()).append('\n');
    s.append("data_tiles_served ").append(dataTilesServed()).append('\n');
    s.append("data_tiles_refused ").append(dataTilesRefused()).append('\n');
    s.append("not_found ").append(notFound()).append('\n');
    Instant begin = outageBegin();
    if (begin != null) {
      s.append("outage_begin_ms ").append(begin.toEpochMilli()).append('\n');
      s.append("outage_end_ms ").append(begin.plus(faults.outageFor()).toEpochMilli()).append('\n');
    }
    return s.toString();
  }

  private @Nullable Instant outageBegin() {
    Instant first = firstRequest.get();
    return first == null || faults.outageFor().isZero() ? null : first.plus(faults.outageAfter());
  }

  /**
   * Waits and refuses as the faults say.
   *
   * @return whether the request was refused, and so has its answer
   */
  private boolean refused(HttpExchange x, boolean data) throws IOException {
    Instant now = Instant.now();
    Instant begin = outageBegin();
    boolean outage =
        begin != null && !now.isBefore(begin) && now.isBefore(begin.plus(faults.outageFor()));
    boolean failure = faults.failRate() > 0 && random.nextDouble() < faults.failRate();
    try {
      Thread.sleep(faults.latency());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("interrupted while an answer was delayed");
    }
    if (data && (outage || failure)) {
      dataTilesRefused.increment();
    }
    if (outage) {
      text(x, 503, "outage\n");
    } else if (failure) {
      x.getResponseHeaders().set("Retry-After", "1");
      text(x, 503, "try again\n");
    }
    return outage || failure;
  }

  private void file(HttpExchange x, String path) throws IOException {
    Matcher m = LOG_FILE.matcher(path);
    // Only paths that a log can have, so nothing outside the directory can be named.
    if (!m.matches() || !SavedLog.isLogPath(m.group(2))) {
      missing(x);
      return;
    }
    String name = m.group(2);
    boolean data = name.startsWith("tile/data/");
    if (data) {
      firstRequest.compareAndSet(null, Instant.now());
      dataTileRequests.increment();
    }
    if (refused(x, data)) {
      return;
    }
    Optional<Saved> found = Optional.empty();
    if (replaced != null) {
      found = new SavedLog(replaced.resolve(m.group(1))).read(name);
    }
    if (found.isEmpty()) {
      found = new SavedLog(dir.resolve(m.group(1))).read(name);
    }
    if (found.isEmpty()) {
      missing(x);
      return;
    }
    if (data) {
      dataTilesServed.increment();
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
