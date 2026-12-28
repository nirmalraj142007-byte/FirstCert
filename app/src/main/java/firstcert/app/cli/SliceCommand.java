package firstcert.app.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.app.cli.CtSupport.EntryRange;
import firstcert.app.config.Config;
import firstcert.app.eval.SliceFetcher;
import firstcert.app.results.RunInfo;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * {@code slice measure} fetches a few tiles spread evenly over a time range and tells what the
 * whole range would cost. {@code slice fetch} downloads it, in files under {@code <out>/<log>/};
 * run again after an interruption it goes on with what is missing.
 */
final class SliceCommand {
  private static final ObjectMapper JSON = new ObjectMapper();

  /** Tuning never sees the evaluation window. */
  private static final Instant WINDOW_START = Instant.parse("2027-01-01T00:00:00Z");

  /** Requests at the same time to one log, at most. */
  private static final int MAX_THREADS = 8;

  private SliceCommand() {}

  static void run(List<String> args, PrintStream out) {
    String sub = args.isEmpty() ? "" : args.getFirst();
    if (!sub.equals("measure") && !sub.equals("fetch")) {
      throw new Args.UsageException("slice needs a subcommand: measure | fetch");
    }
    Args a = Args.parse(args.subList(1, args.size()), Set.of());
    if (CtSupport.time(a, "to").isAfter(WINDOW_START)) {
      throw new Args.UsageException("--to is inside the evaluation window, from " + WINDOW_START);
    }
    int threads = a.integer("threads", Config.fromEnv(System.getenv()).maxFetchPerLog());
    if (threads < 1 || threads > MAX_THREADS) {
      throw new Args.UsageException("--threads must be 1 to " + MAX_THREADS);
    }
    List<LogInfo> all = CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST));
    List<LogInfo> logs = new ArrayList<>();
    for (String name : a.required("log").split(",", -1)) {
      logs.add(LogList.byName(all, name.trim()));
    }
    try {
      if (sub.equals("measure")) {
        measure(a, logs, threads, out);
      } else {
        fetch(a, logs, threads, out);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("slice " + sub + " failed", e);
    }
  }

  private static void measure(Args a, List<LogInfo> logs, int threads, PrintStream out)
      throws IOException {
    int tilesPerLog = a.integer("tiles", 20) / logs.size();
    if (tilesPerLog < 1) {
      throw new Args.UsageException("--tiles must be at least the number of logs");
    }
    for (LogInfo log : logs) {
      TileClient client = CtSupport.tileClient();
      TileSource source = CtSupport.patientSource(client);
      EntryRange range = CtSupport.range(client, source, log, a);
      long tiles = range.endTile() - range.firstTile();
      List<Long> sample = new ArrayList<>();
      for (int i = 0; i < tilesPerLog; i++) {
        sample.add(range.firstTile() + tiles * (2L * i + 1) / (2L * tilesPerLog));
      }
      long before = client.bytesReceived();
      SliceFetcher.Sample s = new SliceFetcher(source, log, threads).measure(sample);
      long received = client.bytesReceived() - before;
      double scale = (double) tiles / s.tiles();
      out.println("log\t" + log.name());
      out.println("entries in range\t" + (range.to() - range.from()));
      out.println("tiles in range\t" + tiles);
      out.printf(
          Locale.ROOT,
          "sample\t%d tiles, %d entries, %,d bytes received, %,d bytes on disk%n",
          s.tiles(),
          s.entries(),
          received,
          s.fileBytes());
      out.printf(
          Locale.ROOT,
          "sample time\t%d ms per tile, %d ms for all with %d threads%n",
          s.fetchMillis() / s.tiles(),
          s.wallMillis(),
          threads);
      out.printf(Locale.ROOT, "whole range, download\t%.2f GB%n", received * scale / 1e9);
      out.printf(Locale.ROOT, "whole range, disk\t%.2f GB%n", s.fileBytes() * scale / 1e9);
      out.printf(
          Locale.ROOT,
          "whole range, time\t%.0f to %.0f minutes%n",
          s.fetchMillis() * scale / threads / 60_000,
          s.wallMillis() * scale / 60_000);
    }
  }

  /** Downloads all logs at the same time; they are on different servers. */
  private static void fetch(Args a, List<LogInfo> logs, int threads, PrintStream out)
      throws IOException {
    List<Future<String>> runs = new ArrayList<>();
    // close() waits for every log, also when another one has failed.
    try (ExecutorService perLog = Executors.newFixedThreadPool(logs.size())) {
      for (LogInfo log : logs) {
        runs.add(perLog.submit(() -> fetch(a, log, threads)));
      }
    }
    for (Future<String> run : runs) {
      try {
        out.println(run.get());
      } catch (ExecutionException e) {
        if (e.getCause() instanceof Args.UsageException usage) {
          throw usage;
        }
        throw new IOException("run the same command again to go on", e.getCause());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted", e);
      }
    }
  }

  private static String fetch(Args a, LogInfo log, int threads) throws IOException {
    TileClient client = CtSupport.tileClient();
    TileSource source = CtSupport.patientSource(client);
    Path dir = Path.of(a.get("out", "build/tuning/slice")).resolve(log.name());
    EntryRange range = savedRange(dir, client, source, log, a);
    SliceFetcher.Result r =
        new SliceFetcher(source, log, threads).fetch(dir, range.firstTile(), range.endTile());
    return String.format(
        Locale.ROOT,
        "%s\t%d files (%d were there), %d entries and %d rejected in this run,"
            + " %,d bytes received",
        log.name(),
        r.files(),
        r.skipped(),
        r.entries(),
        r.rejected(),
        client.bytesReceived());
  }

  /** The range of the slice, searched in the log once and then kept in {@code slice.json}. */
  private static EntryRange savedRange(
      Path dir, TileClient client, TileSource source, LogInfo log, Args a) throws IOException {
    String from = CtSupport.time(a, "from").toString();
    String to = CtSupport.time(a, "to").toString();
    Path file = dir.resolve("slice.json");
    if (Files.exists(file)) {
      JsonNode saved = JSON.readTree(file.toFile());
      if (!saved.path("from").asText().equals(from) || !saved.path("to").asText().equals(to)) {
        throw new Args.UsageException(dir + " holds a slice of another time range");
      }
      return new EntryRange(
          saved.path("first_entry").longValue(), saved.path("end_entry").longValue());
    }
    EntryRange range = CtSupport.range(client, source, log, a);
    RunInfo run = RunInfo.create(Config.fromEnv(System.getenv()));
    ObjectNode doc =
        JSON.createObjectNode()
            .put("env", run.env())
            .put("git_sha", run.gitSha())
            .put("run_id", run.runId())
            .put("log", log.name())
            .put("from", from)
            .put("to", to)
            .put("first_entry", range.from())
            .put("end_entry", range.to());
    Files.createDirectories(dir);
    Path tmp = dir.resolve("slice.json.tmp");
    JSON.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), doc);
    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
    return range;
  }
}
