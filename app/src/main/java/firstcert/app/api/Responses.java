package firstcert.app.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.OutputStream;

/** Writes responses; every one has Content-Type, nosniff and a Cache-Control. */
final class Responses {
  static final ObjectMapper MAPPER = new ObjectMapper();

  static final String NO_STORE = "no-store";
  private static final String JSON = "application/json; charset=utf-8";

  private Responses() {}

  static void send(HttpExchange x, int status, String type, String cache, byte[] body)
      throws IOException {
    x.getResponseHeaders().set("Content-Type", type);
    x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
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

  static void methodNotAllowed(HttpExchange x, String allowed) throws IOException {
    x.getResponseHeaders().set("Allow", allowed);
    error(x, 405, "method_not_allowed");
  }
}
