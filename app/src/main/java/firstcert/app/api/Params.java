package firstcert.app.api;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** The query parameters of a request, each at most once. Every problem names the parameter. */
final class Params {
  static final int MAX_LENGTH = 256;

  private static final Pattern DAY = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
  private static final Pattern NUMBER = Pattern.compile("[0-9]{1,9}");

  /** A query parameter that is missing, unknown, repeated, too long or has a bad value. */
  static final class BadParameter extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final String field;

    BadParameter(String field) {
      super("bad parameter " + field, null, false, false);
      this.field = field;
    }

    void answer(HttpExchange x) throws IOException {
      Responses.json(
          x,
          400,
          Responses.MAPPER.createObjectNode().put("error", "bad_parameter").put("field", field));
    }
  }

  private final Map<String, String> values = new HashMap<>();

  /**
   * @param known the names that are allowed
   * @throws BadParameter for any other
   */
  Params(HttpExchange x, Set<String> known) {
    String rawQuery = x.getRequestURI().getRawQuery();
    for (String pair : rawQuery == null ? List.<String>of() : List.of(rawQuery.split("&", -1))) {
      if (pair.isEmpty()) {
        continue;
      }
      int eq = pair.indexOf('=');
      String name = decode(eq < 0 ? pair : pair.substring(0, eq), "query");
      if (!known.contains(name)) {
        throw new BadParameter(name.length() > MAX_LENGTH ? "query" : name);
      }
      String value = decode(eq < 0 ? "" : pair.substring(eq + 1), name);
      if (value.length() > MAX_LENGTH || values.put(name, value) != null) {
        throw new BadParameter(name);
      }
    }
  }

  private static String decode(String s, String field) {
    try {
      return URLDecoder.decode(s, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      throw new BadParameter(field);
    }
  }

  @Nullable String text(String name) {
    return values.get(name);
  }

  /** A UTC day, or null if it is not given. */
  @Nullable LocalDate day(String name) {
    String value = values.get(name);
    if (value == null) {
      return null;
    }
    if (DAY.matcher(value).matches()) {
      try {
        LocalDate day = LocalDate.parse(value);
        if (day.getYear() >= 1) {
          return day;
        }
      } catch (DateTimeParseException e) {
        throw new BadParameter(name);
      }
    }
    throw new BadParameter(name);
  }

  /** A number from 1 to {@code max}. */
  int number(String name, int fallback, int max) {
    String value = values.get(name);
    if (value == null) {
      return fallback;
    }
    int number = NUMBER.matcher(value).matches() ? Integer.parseInt(value) : 0;
    if (number < 1 || number > max) {
      throw new BadParameter(name);
    }
    return number;
  }

  /** One of these words; null if it is not given. */
  @Nullable String oneOf(String name, Set<String> words) {
    String value = values.get(name);
    if (value != null && !words.contains(value)) {
      throw new BadParameter(name);
    }
    return value;
  }
}
