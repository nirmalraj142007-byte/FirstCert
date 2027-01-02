package firstcert.app.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import firstcert.app.db.DbException;
import java.io.IOException;
import java.io.OutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Writes responses; every one has Content-Type, a Cache-Control and the security headers. */
final class Responses {
  static final ObjectMapper MAPPER = new ObjectMapper();

  static final String NO_STORE = "no-store";
  static final String JSON = "application/json; charset=utf-8";

  private static final Logger LOG = LoggerFactory.getLogger(Responses.class);

  /**
   * The pages load everything from this server and have no frames, plug-ins or forms. The four
   * directives after the first do not fall back to it, or are stricter. There are no CORS headers:
   * other sites cannot read the answers.
   */
  static final String CONTENT_SECURITY_POLICY =
      "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; object-src 'none';"
          + " form-action 'none'";

  private Responses() {}

  static void send(HttpExchange x, int status, String type, String cache, byte[] body)
      throws IOException {
    x.getResponseHeaders().set("Content-Type", type);
    x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
    x.getResponseHeaders().set("Content-Security-Policy", CONTENT_SECURITY_POLICY);
    x.getResponseHeaders().set("Referrer-Policy", "no-referrer");
    x.getResponseHeaders().set("Cache-Control", cache);
    if (x.getRequestMethod().equals("HEAD")) {
      x.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
      x.sendResponseHeaders(status, -1);
      return;
    }
    // For the JDK server a length of 0 means "unknown", -1 means "no body".
    x.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    try (OutputStream out = x.getResponseBody()) {
      out.write(body);
    }
  }

  /** A JSON response that is never cached. */
  static void json(HttpExchange x, int status, ObjectNode body) throws IOException {
    try {
      send(x, status, JSON, NO_STORE, MAPPER.writeValueAsBytes(body));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("cannot write a response as JSON", e);
    }
  }

  static void error(HttpExchange x, int status, String error) throws IOException {
    json(x, status, MAPPER.createObjectNode().put("error", error));
  }

  static void databaseUnavailable(HttpExchange x, DbException e) throws IOException {
    LOG.error("cannot read alerts", e);
    x.getResponseHeaders().set("Retry-After", "5");
    error(x, 503, "database_unavailable");
  }

  static void methodNotAllowed(HttpExchange x, String allowed) throws IOException {
    x.getResponseHeaders().set("Allow", allowed);
    error(x, 405, "method_not_allowed");
  }
}
