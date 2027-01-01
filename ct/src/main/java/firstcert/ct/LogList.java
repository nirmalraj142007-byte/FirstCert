package firstcert.ct;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** Reads the tiled (static-ct-api) logs from a Chrome v3 log list. */
public final class LogList {
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private LogList() {}

  /**
   * One tiled log as listed under {@code operators[].tiled_logs[]}.
   *
   * @param origin the first line of its checkpoints and the name of its key: the submission prefix
   *     without the scheme and without a slash at the end
   */
  @SuppressWarnings("ArrayRecordComponent") // byte[] fields are part of the phase-1 interface
  public record LogInfo(
      String operator,
      String description,
      byte[] logId,
      byte[] publicKeyDer,
      String origin,
      URI monitoringPrefix,
      Instant temporalStart,
      Instant temporalEnd,
      String state) {

    /** Short lowercase name: the last word of the description, e.g. {@code sycamore2027h1}. */
    public String name() {
      String d = description.trim();
      int space = Math.max(d.lastIndexOf(' '), d.lastIndexOf('\t'));
      return d.substring(space + 1).toLowerCase(Locale.ROOT);
    }

    /** The same log, read from another server that has the same files. */
    public LogInfo readFrom(URI prefix) {
      return new LogInfo(
          operator,
          description,
          logId,
          publicKeyDer,
          origin,
          prefix,
          temporalStart,
          temporalEnd,
          state);
    }

    /** True when {@code at} lies in [temporalStart, temporalEnd). */
    public boolean covers(Instant at) {
      return !at.isBefore(temporalStart) && at.isBefore(temporalEnd);
    }

    /** True when this log is run by Let's Encrypt. */
    public boolean isLetsEncrypt() {
      return operator.toLowerCase(Locale.ROOT).contains("let's encrypt");
    }
  }

  /** Parses every {@code operators[].tiled_logs[]} entry of a Chrome v3 log list. */
  public static List<LogInfo> parse(InputStream chromeV3Json) {
    JsonNode root;
    try {
      root = MAPPER.readTree(chromeV3Json);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read log list", e);
    }
    List<LogInfo> out = new ArrayList<>();
    for (JsonNode op : root.path("operators")) {
      String operator = required(op, "name");
      for (JsonNode log : op.path("tiled_logs")) {
        out.add(toLogInfo(operator, log));
      }
    }
    return List.copyOf(out);
  }

  /** Logs in state {@code usable} whose temporal interval contains {@code at}. */
  public static List<LogInfo> candidates(List<LogInfo> logs, Instant at) {
    return logs.stream().filter(l -> l.state().equals("usable") && l.covers(at)).toList();
  }

  /** Finds a log by short name or full description, ignoring case. */
  public static LogInfo byName(List<LogInfo> logs, String name) {
    for (LogInfo l : logs) {
      if (l.name().equalsIgnoreCase(name) || l.description().equalsIgnoreCase(name)) {
        return l;
      }
    }
    throw new IllegalArgumentException("no tiled log named " + name);
  }

  private static LogInfo toLogInfo(String operator, JsonNode log) {
    String description = required(log, "description");
    Base64.Decoder b64 = Base64.getDecoder();
    String prefix = required(log, "monitoring_url");
    if (!prefix.endsWith("/")) {
      prefix = prefix + "/";
    }
    JsonNode interval = log.path("temporal_interval");
    Instant start =
        interval.has("start_inclusive")
            ? Instant.parse(interval.get("start_inclusive").asText())
            : Instant.MIN;
    Instant end =
        interval.has("end_exclusive")
            ? Instant.parse(interval.get("end_exclusive").asText())
            : Instant.MAX;
    return new LogInfo(
        operator,
        description,
        b64.decode(required(log, "log_id")),
        b64.decode(required(log, "key")),
        required(log, "submission_url").replaceFirst("^https?://", "").replaceFirst("/+$", ""),
        URI.create(prefix),
        start,
        end,
        state(log.path("state")));
  }

  private static String state(JsonNode state) {
    Iterator<String> names = state.fieldNames();
    return names.hasNext() ? names.next() : "unknown";
  }

  private static String required(JsonNode node, String field) {
    JsonNode v = node.get(field);
    if (v == null || !v.isTextual()) {
      throw new IllegalArgumentException("log list: missing field " + field);
    }
    return v.asText();
  }
}
