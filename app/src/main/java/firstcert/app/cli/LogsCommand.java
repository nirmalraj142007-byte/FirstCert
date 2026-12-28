package firstcert.app.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import firstcert.app.config.Config;
import firstcert.app.results.RunInfo;
import firstcert.ct.Checkpoint;
import firstcert.ct.CtFetchException;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.MalformedCheckpointException;
import firstcert.ct.TileClient;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** {@code logs candidates}, {@code logs growth} and {@code logs range}. */
final class LogsCommand {
  private static final Logger LOG = LoggerFactory.getLogger(LogsCommand.class);
  private static final ObjectMapper JSON =
      new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  private LogsCommand() {}

  static void run(List<String> args, PrintStream out) {
    if (args.isEmpty()) {
      throw new Args.UsageException("logs needs a subcommand: candidates | growth | range");
    }
    Args a = Args.parse(args.subList(1, args.size()), Set.of());
    switch (args.get(0)) {
      case "candidates" -> candidates(a, out);
      case "growth" -> growth(a, out);
      case "range" -> range(a, out);
      default -> throw new Args.UsageException("unknown logs subcommand: " + args.get(0));
    }
  }

  private static void candidates(Args a, PrintStream out) {
    Instant at = CtSupport.parseAt(a.get("at", CtSupport.DEFAULT_AT));
    List<LogInfo> logs =
        LogList.candidates(
            CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST)), at);
    String fmt = "%-20s %-16s %-7s %-20s %-20s %s%n";
    out.printf(Locale.ROOT, fmt, "NAME", "OPERATOR", "STATE", "START", "END", "MONITORING_PREFIX");
    for (LogInfo l : logs) {
      out.printf(
          Locale.ROOT,
          fmt,
          l.name(),
          l.operator(),
          l.state(),
          l.temporalStart(),
          l.temporalEnd(),
          l.monitoringPrefix());
    }
    out.printf(Locale.ROOT, "%d tiled logs usable at %s%n", logs.size(), at);
  }

  private static void range(Args a, PrintStream out) {
    LogInfo log =
        LogList.byName(
            CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST)),
            a.required("log"));
    TileClient client = CtSupport.tileClient();
    CtSupport.EntryRange r = CtSupport.range(client, CtSupport.patientSource(client), log, a);
    out.println("log\t" + log.name());
    out.println("first entry\t" + r.from());
    out.println("end entry (exclusive)\t" + r.to());
    out.println("entries\t" + (r.to() - r.from()));
    out.println("first tile\t" + r.firstTile());
    out.println("end tile (exclusive)\t" + r.endTile());
  }

  /** Per-log running totals for the summary. */
  private static final class Series {
    final LogInfo log;
    int samples;
    int errors;
    @Nullable Instant firstTime;
    long firstSize;
    @Nullable Instant lastTime;
    long lastSize;

    Series(LogInfo log) {
      this.log = log;
    }

    void add(Instant t, long size) {
      if (firstTime == null) {
        firstTime = t;
        firstSize = size;
      }
      lastTime = t;
      lastSize = size;
      samples++;
    }

    double entriesPerDay() {
      if (firstTime == null || lastTime == null || !lastTime.isAfter(firstTime)) {
        return 0;
      }
      double seconds = Duration.between(firstTime, lastTime).toMillis() / 1000.0;
      return (lastSize - firstSize) / seconds * 86_400;
    }
  }

  private static void growth(Args a, PrintStream out) {
    int minutes = a.integer("minutes", 60);
    int intervalSeconds = a.integer("interval-seconds", 60);
    if (minutes < 1 || intervalSeconds < 1) {
      throw new Args.UsageException("--minutes and --interval-seconds must be positive");
    }
    String atText = a.get("at", CtSupport.DEFAULT_AT);
    List<LogInfo> all = CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST));
    List<LogInfo> logs = chosenLogs(all, a.get("logs"), CtSupport.parseAt(atText));
    RunInfo run = RunInfo.create(Config.fromEnv(System.getenv()));
    Path dir = Path.of(a.get("out", "results/raw/log_growth"));
    Path csv = dir.resolve(run.runId() + ".csv");
    Path summary = dir.resolve(run.runId() + ".summary.json");
    TileClient client = CtSupport.tileClient();
    Map<String, Series> series = new LinkedHashMap<>();
    logs.forEach(l -> series.put(l.name(), new Series(l)));
    Instant started = Instant.now();
    MDC.put("job", "log_growth/" + run.runId());
    try {
      Files.createDirectories(dir);
      out.println("csv:     " + csv);
      out.println("summary: " + summary);
      out.flush();
      try (BufferedWriter w =
          Files.newBufferedWriter(csv, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
        w.write("log,time,tree_size,env,git_sha,run_id\n");
        int rounds = (int) ((long) minutes * 60 / intervalSeconds);
        for (int round = 0; round <= rounds; round++) {
          sleepUntil(started.plusSeconds((long) round * intervalSeconds));
          for (Series s : series.values()) {
            sample(client, s, w, run);
          }
          w.flush();
          writeSummary(
              summary, run, started, atText, minutes, intervalSeconds, series, round == rounds);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write " + dir, e);
    } finally {
      MDC.remove("job");
    }
    for (Series s : series.values()) {
      out.printf(Locale.ROOT, "%-20s %,.0f entries/day%n", s.log.name(), s.entriesPerDay());
    }
  }

  private static List<LogInfo> chosenLogs(List<LogInfo> all, @Nullable String names, Instant at) {
    if (names == null) {
      return LogList.candidates(all, at);
    }
    List<LogInfo> out = new ArrayList<>();
    for (String n : Arrays.asList(names.split(",", -1))) {
      out.add(LogList.byName(all, n.trim()));
    }
    return out;
  }

  private static void sample(TileClient client, Series s, BufferedWriter w, RunInfo run)
      throws IOException {
    try {
      Checkpoint cp = client.fetchCheckpoint(s.log);
      Instant t = Instant.now();
      s.add(t, cp.treeSize());
      w.write(
          String.join(
                  ",",
                  s.log.name(),
                  t.toString(),
                  Long.toString(cp.treeSize()),
                  run.env(),
                  run.gitSha(),
                  run.runId())
              + "\n");
    } catch (CtFetchException | MalformedCheckpointException e) {
      s.errors++;
      LOG.warn("checkpoint sample failed for {}: {}", s.log.name(), e.getMessage());
    }
  }

  private static void writeSummary(
      Path path,
      RunInfo run,
      Instant started,
      String at,
      int minutes,
      int intervalSeconds,
      Map<String, Series> series,
      boolean finished)
      throws IOException {
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("kind", "log_growth");
    doc.put("run_id", run.runId());
    doc.put("env", run.env());
    doc.put("git_sha", run.gitSha());
    doc.put("started", started.toString());
    doc.put("updated", Instant.now().toString());
    doc.put("finished", finished);
    doc.put("at", at);
    doc.put("planned_minutes", minutes);
    doc.put("interval_seconds", intervalSeconds);
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Series s : series.values()) {
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("log", s.log.name());
      r.put("operator", s.log.operator());
      r.put("samples", s.samples);
      r.put("errors", s.errors);
      r.put("first_time", String.valueOf(s.firstTime));
      r.put("first_size", s.firstSize);
      r.put("last_time", String.valueOf(s.lastTime));
      r.put("last_size", s.lastSize);
      r.put("entries_per_day", Math.round(s.entriesPerDay()));
      rows.add(r);
    }
    doc.put("logs", rows);
    Map<String, Object> selection = new LinkedHashMap<>();
    selection.put(
        "rule",
        "state usable; temporal interval contains 'at'; the highest-volume Let's Encrypt log and"
            + " the highest-volume log of any other operator");
    selection.put("letsencrypt", top(series, true).orElse(null));
    selection.put("other", top(series, false).orElse(null));
    doc.put("selection", selection);
    Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
    JSON.writeValue(tmp.toFile(), doc);
    Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private static Optional<String> top(Map<String, Series> series, boolean letsEncrypt) {
    return series.values().stream()
        .filter(s -> s.log.isLetsEncrypt() == letsEncrypt && s.samples >= 2)
        .max(Comparator.comparingDouble(Series::entriesPerDay))
        .map(s -> s.log.name());
  }

  private static void sleepUntil(Instant t) {
    long ms = Duration.between(Instant.now(), t).toMillis();
    if (ms <= 0) {
      return;
    }
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    }
  }
}
