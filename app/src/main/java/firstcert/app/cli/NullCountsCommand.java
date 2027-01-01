package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.pipeline.LogAccess;
import firstcert.app.results.ResultFiles;
import firstcert.app.results.RunInfo;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TileSearch;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@code null-counts}: the log entries of every day (UTC) that is over, for each log. They show
 * what the null baseline's number of domains a day ({@link firstcert.app.detect.NullDetector})
 * stands for.
 */
final class NullCountsCommand {
  private static final String LOGS = "sycamore2027h1,parcelyard2027h1";

  private NullCountsCommand() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of());
    List<LocalDate> days = days(date(a, "from"), date(a, "to"), Instant.now());
    List<LogInfo> all = CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST));
    TileClient client = CtSupport.tileClient();
    LogAccess access = CtSupport.access(client);
    List<String> rows = new ArrayList<>();
    for (String name : a.get("log", LOGS).split(",", -1)) {
      LogInfo log = LogList.byName(all, name);
      long size = access.files().checkpoint(log).treeSize();
      TileSearch search = new TileSearch(CtSupport.tiles(access, client), log, size);
      long first = search.firstAtOrAfter(start(days.getFirst()));
      for (LocalDate day : days) { // without a gap, so each day ends where the next one starts
        long end = search.firstAtOrAfter(start(day.plusDays(1)));
        long entries = end - first;
        first = end;
        rows.add(day + "," + name + "," + entries);
        out.println(day + "\t" + name + "\t" + entries);
      }
    }
    RunInfo run = RunInfo.create(Config.fromEnv(System.getenv()));
    Path dir = Path.of(a.get("out", ResultFiles.RAW.resolve("null").toString()));
    out.println("saved\t" + ResultFiles.writeCsv(dir, run, "day,log,entries", rows));
  }

  /** The days of the range, both ends included, that were over ten minutes ago. */
  static List<LocalDate> days(LocalDate from, LocalDate to, Instant now) {
    List<LocalDate> over =
        from.datesUntil(to.plusDays(1))
            .filter(d -> start(d.plusDays(1)).plusSeconds(600).isBefore(now))
            .toList();
    if (over.isEmpty()) {
      throw new Args.UsageException("no day from " + from + " to " + to + " is over yet");
    }
    return over;
  }

  private static Instant start(LocalDate day) {
    return day.atStartOfDay(ZoneOffset.UTC).toInstant();
  }

  private static LocalDate date(Args a, String option) {
    try {
      return LocalDate.parse(a.required(option));
    } catch (DateTimeParseException e) {
      throw new Args.UsageException("--" + option + " must be a date such as 2027-01-01");
    }
  }
}
