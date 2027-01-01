package firstcert.app.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import firstcert.app.api.ClusterMonitor.Body;
import firstcert.app.api.ClusterMonitor.TooManyJobsException;
import firstcert.app.db.DbException;
import java.io.IOException;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** {@code GET /api/cluster[?job=<id>]}: workers, units and the audit of the newest or this job. */
final class ClusterHandler implements HttpHandler {
  private static final Pattern JOB = Pattern.compile("job=([0-9]{1,18})");

  private final ClusterMonitor monitor;

  ClusterHandler(ClusterMonitor monitor) {
    this.monitor = monitor;
  }

  @Override
  public void handle(HttpExchange x) throws IOException {
    if (!x.getRequestMethod().equals("GET")) {
      Responses.methodNotAllowed(x, "GET");
      return;
    }
    String query = x.getRequestURI().getRawQuery();
    Matcher job = JOB.matcher(query == null ? "" : query);
    if (query != null && !job.matches()) {
      Responses.json(
          x,
          400,
          Responses.MAPPER.createObjectNode().put("error", "bad_parameter").put("field", "job"));
      return;
    }
    Optional<Body> body;
    try {
      body =
          query == null ? Optional.of(monitor.newest()) : monitor.job(Long.parseLong(job.group(1)));
    } catch (DbException e) { // logged by the monitor, once for an outage
      x.getResponseHeaders().set("Retry-After", "1");
      Responses.error(x, 503, "database_unavailable");
      return;
    } catch (TooManyJobsException e) {
      x.getResponseHeaders().set("Retry-After", "10");
      Responses.error(x, 503, "too_many_jobs");
      return;
    }
    if (body.isEmpty()) {
      Responses.error(x, 404, "not_found");
      return;
    }
    String accepted = x.getRequestHeaders().getFirst("Accept-Encoding");
    boolean gzip = accepted != null && accepted.contains("gzip");
    x.getResponseHeaders().set("Vary", "Accept-Encoding");
    if (gzip) {
      x.getResponseHeaders().set("Content-Encoding", "gzip");
    }
    Responses.send(x, 200, Responses.JSON, Responses.NO_STORE, body.get().bytes(gzip));
  }
}
