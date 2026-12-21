package firstcert.app.cli;

import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

/** Shared helpers for the CT subcommands. */
final class CtSupport {
  static final String DEFAULT_LOG_LIST = "data/ct/log_list.json";
  static final String DEFAULT_AT = "2027-03-19";

  private CtSupport() {}

  static List<LogInfo> loadLogList(String path) {
    try (InputStream in = Files.newInputStream(Path.of(path))) {
      return LogList.parse(in);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read log list " + path, e);
    }
  }

  /** Accepts a date (midnight UTC) or a full instant. */
  static Instant parseAt(String s) {
    try {
      return s.contains("T")
          ? Instant.parse(s)
          : LocalDate.parse(s).atStartOfDay(ZoneOffset.UTC).toInstant();
    } catch (java.time.format.DateTimeParseException e) {
      throw new Args.UsageException("--at must be a date or instant, got " + s);
    }
  }

  static TileClient tileClient() {
    HttpClient http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    return new TileClient(http, Duration.ofSeconds(30), TileClient.userAgent(Main.version()));
  }
}
