package firstcert.app.api;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import firstcert.app.db.AlertQueries;
import firstcert.app.db.AlertQueries.AlertRow;
import firstcert.app.db.DbException;
import firstcert.core.match.MatchType;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@code GET /api/alerts?day=YYYY-MM-DD&limit=1..200}: the alerts of one UTC day. */
final class AlertsHandler implements HttpHandler {
  private static final Logger LOG = LoggerFactory.getLogger(AlertsHandler.class);

  private static final int DEFAULT_LIMIT = 50;
  private static final int MAX_LIMIT = 200;
  private static final String RETRY_AFTER_SECONDS = "5";

  private static final Pattern DAY = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
  private static final Pattern LIMIT = Pattern.compile("[0-9]{1,3}");

  private record Request(LocalDate day, int limit) {}

  /** A query parameter that is missing, unknown, repeated or has a bad value. */
  private static final class BadParameter extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final String field;

    BadParameter(String field) {
      super("bad parameter " + field, null, false, false);
      this.field = field;
    }
  }

  private final AlertQueries queries;

  AlertsHandler(AlertQueries queries) {
    this.queries = queries;
  }

  @Override
  public void handle(HttpExchange x) throws IOException {
    if (!x.getRequestMethod().equals("GET")) {
      Responses.methodNotAllowed(x, "GET");
      return;
    }
    Request request;
    try {
      request = parse(x.getRequestURI().getRawQuery());
    } catch (BadParameter e) {
      ObjectNode body = Responses.MAPPER.createObjectNode();
      body.put("error", "bad_parameter").put("field", e.field);
      Responses.json(x, 400, body);
      return;
    }
    List<AlertRow> rows;
    try {
      rows = queries.byDay(request.day(), request.limit());
    } catch (DbException e) {
      LOG.error("cannot read alerts", e);
      x.getResponseHeaders().set("Retry-After", RETRY_AFTER_SECONDS);
      Responses.error(x, 503, "database_unavailable");
      return;
    }
    Responses.json(x, 200, json(rows));
  }

  private static Request parse(@Nullable String rawQuery) {
    Map<String, String> values = new HashMap<>();
    if (rawQuery != null) {
      for (String pair : rawQuery.split("&", -1)) {
        if (pair.isEmpty()) {
          continue;
        }
        int eq = pair.indexOf('=');
        String name = decode(eq < 0 ? pair : pair.substring(0, eq), "query");
        if (!name.equals("day") && !name.equals("limit")) {
          throw new BadParameter(name);
        }
        String value = decode(eq < 0 ? "" : pair.substring(eq + 1), name);
        if (values.put(name, value) != null) {
          throw new BadParameter(name);
        }
      }
    }
    return new Request(day(values.get("day")), limit(values.get("limit")));
  }

  private static String decode(String s, String field) {
    try {
      return URLDecoder.decode(s, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      throw new BadParameter(field);
    }
  }

  private static LocalDate day(@Nullable String value) {
    if (value == null || !DAY.matcher(value).matches()) {
      throw new BadParameter("day");
    }
    try {
      LocalDate day = LocalDate.parse(value);
      if (day.getYear() < 1) {
        throw new BadParameter("day");
      }
      return day;
    } catch (DateTimeParseException e) {
      throw new BadParameter("day");
    }
  }

  private static int limit(@Nullable String value) {
    if (value == null) {
      return DEFAULT_LIMIT;
    }
    if (!LIMIT.matcher(value).matches()) {
      throw new BadParameter("limit");
    }
    int limit = Integer.parseInt(value);
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new BadParameter("limit");
    }
    return limit;
  }

  private static ObjectNode json(List<AlertRow> rows) {
    ObjectNode body = Responses.MAPPER.createObjectNode();
    ArrayNode items = body.putArray("items");
    for (AlertRow a : rows) {
      ObjectNode o = items.addObject();
      o.put("id", a.id());
      o.put("leaf_hash", HexFormat.of().formatHex(a.leafHash()));
      o.put("log", a.log());
      o.put("entry_idx", a.entryIndex());
      o.put("ct_time", a.ctTime().toString());
      o.put("name", a.name());
      o.put("skeleton", a.skeleton());
      o.put("registrable", a.registrable());
      o.put("brand", a.brand());
      MatchType type = a.matchType();
      if (type == null) {
        o.putNull("match_type").putNull("span");
      } else {
        o.put("match_type", type.name());
        o.putArray("span").add(a.spanStart()).add(a.spanEnd());
      }
      o.put("score", a.score());
    }
    return body;
  }
}
