package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.ct.HttpTileSource;
import firstcert.ct.LogFiles;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.RetryingTileSource;
import firstcert.ct.TileClient;
import firstcert.ct.TileSearch;
import firstcert.ct.TileSource;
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

  private static final int MAX_REQUESTS = 8;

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
    return parseTime("at", s);
  }

  /** The value of a required option, a date (midnight UTC) or a full instant. */
  static Instant time(Args a, String option) {
    return parseTime(option, a.required(option));
  }

  private static Instant parseTime(String option, String s) {
    try {
      return s.contains("T")
          ? Instant.parse(s)
          : LocalDate.parse(s).atStartOfDay(ZoneOffset.UTC).toInstant();
    } catch (java.time.format.DateTimeParseException e) {
      throw new Args.UsageException("--" + option + " must be a date or instant, got " + s);
    }
  }

  /** The entries of a log from one time (inclusive) to another (exclusive). */
  record EntryRange(long from, long to) {
    long firstTile() {
      return from / TileClient.FULL_WIDTH;
    }

    /** One past the last tile that holds an entry of the range. */
    long endTile() {
      return Math.ceilDiv(to, (long) TileClient.FULL_WIDTH);
    }
  }

  /** {@link #range(long, TileSource, LogInfo, Args)} for the current, verified checkpoint. */
  static EntryRange range(TileClient client, TileSource source, LogInfo log, Args a) {
    return range(LogFiles.of(client).checkpoint(log).treeSize(), source, log, a);
  }

  /** The entries from {@code --from} to {@code --to} in a log of this size. */
  static EntryRange range(long treeSize, TileSource source, LogInfo log, Args a) {
    Instant from = time(a, "from");
    Instant to = time(a, "to");
    if (!from.isBefore(to)) {
      throw new Args.UsageException("--from must be before --to");
    }
    TileSearch search = new TileSearch(source, log, treeSize);
    return new EntryRange(search.firstAtOrAfter(from), search.firstAtOrAfter(to));
  }

  /** {@code --threads}, the requests to a log at the same time: at most {@value #MAX_REQUESTS}. */
  static int requests(Args a) {
    int threads = a.integer("threads", Config.fromEnv(System.getenv()).maxFetchPerLog());
    if (threads < 1 || threads > MAX_REQUESTS) {
      throw new Args.UsageException("--threads must be 1 to " + MAX_REQUESTS);
    }
    return threads;
  }

  /** Tiles over HTTP; a busy or unreachable log is asked again for about half an hour. */
  static TileSource patientSource(TileClient client) {
    return patient(new HttpTileSource(client));
  }

  /** {@link #patientSource} for another source. */
  static TileSource patient(TileSource source) {
    return new RetryingTileSource(source, 35);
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
