package firstcert.app.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import firstcert.app.api.RateLimiter.Limit;
import firstcert.app.config.Config;
import firstcert.app.db.AlertQueries;
import firstcert.app.db.ClusterQueries;
import firstcert.app.db.Db;
import firstcert.core.match.BrandIndex;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The HTTP server: health checks, the API and the web app. One virtual thread a request. */
public final class ApiServer {
  private static final Logger LOG = LoggerFactory.getLogger(ApiServer.class);
  private static final int STOP_SECONDS = 2;
  private static final String CHARTS = "/charts/";
  private static final String CLUSTER = "/api/cluster";

  private final HttpServer server;
  private final ExecutorService executor;

  private ApiServer(HttpServer server, ExecutorService executor) {
    this.server = server;
    this.executor = executor;
  }

  /**
   * Listens on all interfaces at {@code c.httpPort()}.
   *
   * @param index empty while there is no index; {@code /readyz} then answers 503
   */
  public static ApiServer start(Config c, Db db, Supplier<Optional<BrandIndex>> index) {
    HttpServer server;
    try {
      server = HttpServer.create(new InetSocketAddress("0.0.0.0", c.httpPort()), 0);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot listen on port " + c.httpPort(), e);
    }
    AlertQueries queries = new AlertQueries(db);
    HttpHandler health = new HealthHandler(queries, index);
    HttpHandler alerts = new AlertsHandler(queries);
    HttpHandler stats = new StatsHandler(queries, Clock.systemUTC());
    RateLimiter limiter = new RateLimiter(c.rateAllowlist());
    Path published = Path.of(c.resultsDir());
    HttpHandler cluster =
        new ClusterHandler(
            new ClusterMonitor(
                new ClusterQueries(db), KillTests.read(published.resolve("failure.json"))));
    HttpHandler results = new ResultsHandler(published);
    HttpHandler charts = StaticFiles.files(published.resolve("charts"), CHARTS);
    HttpHandler files = StaticFiles.webApp(Path.of(c.webDir()));
    // One context: the server's own routing matches prefixes, so /healthzz would be a health check.
    server.createContext(
        "/",
        x ->
            handle(
                x,
                switch (x.getRequestURI().getPath()) {
                  // The health check of the container has no limit.
                  case "/healthz" -> health;
                  case String p
                      when !limiter.allows(
                          x.getRemoteAddress().getAddress(),
                          p.equals(CLUSTER) ? Limit.CLUSTER : Limit.NORMAL) ->
                      ApiServer::tooMany;
                  case "/readyz" -> health;
                  case "/api/stats" -> stats;
                  case CLUSTER -> cluster;
                  case String p
                      when p.equals(AlertsHandler.PATH) || p.startsWith(AlertsHandler.PATH + "/") ->
                      alerts;
                  case String p when p.startsWith(ResultsHandler.PREFIX) -> results;
                  // API paths never fall back to the web app.
                  case String p when p.equals("/api") || p.startsWith("/api/") ->
                      e -> Responses.error(e, 404, "not_found");
                  case String p when p.startsWith(CHARTS) -> charts;
                  default -> files;
                }));
    ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    server.setExecutor(executor);
    server.start();
    ApiServer api = new ApiServer(server, executor);
    LOG.info("listening on port {}, web files from {}", api.port(), c.webDir());
    return api;
  }

  private static void tooMany(HttpExchange x) throws IOException {
    x.getResponseHeaders().set("Retry-After", "1");
    Responses.error(x, 429, "too_many_requests");
  }

  private static void handle(HttpExchange x, HttpHandler handler) {
    // Not try-with-resources: that would close the exchange before a catch block could answer.
    try {
      handler.handle(x);
    } catch (IOException e) {
      // Almost always a client that went away.
      LOG.debug("cannot answer {}: {}", x.getRequestURI().getRawPath(), e.toString());
    } catch (RuntimeException e) {
      LOG.error("request failed: {}", x.getRequestURI().getRawPath(), e);
      internalError(x);
    } finally {
      x.close();
    }
  }

  private static void internalError(HttpExchange x) {
    if (x.getResponseCode() != -1) {
      return; // the status line has been sent
    }
    try {
      Responses.error(x, 500, "internal_error");
    } catch (IOException e) {
      LOG.debug("cannot send the error response: {}", e.toString());
    }
  }

  /** The port that is listened on. */
  public int port() {
    return server.getAddress().getPort();
  }

  /** Stops accepting requests and gives running ones two seconds. */
  public void stop() {
    server.stop(STOP_SECONDS);
    executor.shutdown();
  }
}
