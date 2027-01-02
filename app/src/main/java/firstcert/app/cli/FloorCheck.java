package firstcert.app.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.app.config.Config;
import firstcert.app.db.Db;
import firstcert.app.db.JobResults;
import firstcert.app.db.JobResults.DayDomains;
import firstcert.app.db.JobResults.Scope;
import firstcert.app.detect.Detectors;
import firstcert.app.results.ResultFiles;
import firstcert.app.results.RunInfo;
import java.io.PrintStream;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * {@code job floors}: the safety rule of amendment 6. The ranking needs the first 2,000 domains of
 * each day; a detector that has stored fewer may have lost some of them below its floor. That day
 * must be replayed for it with a lower one: {@code job create --detectors pc:<floor>}. Exit code 1
 * if there is such a day. {@code --save} keeps the counts in {@code results/raw/floor_check/}.
 */
final class FloorCheck {
  /** The places of a day in the main measure, docs/eval_rules.md. */
  static final int PLACES = 2_000;

  private static final String KIND = "floor_check";

  private FloorCheck() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of("save"));
    long job = a.index("job");
    Config config = Config.fromEnv(System.getenv());
    ObjectNode doc;
    try (Db db = Db.open(config, false)) {
      doc = check(new JobResults(db), job);
    }
    doc.path("days")
        .forEach(d ->
            out.println(
                "%s\t%s\t%d domains\t%s"
                    .formatted(
                        d.path("day").asText(),
                        d.path("detector").asText(),
                        d.path("domains").asLong(),
                        d.path("result").asText())));
    if (a.flag("save")) {
      RunInfo run = RunInfo.create(config);
      out.println(
          "saved\t"
              + ResultFiles.write(ResultFiles.RAW.resolve(KIND), run.runId() + ".json", run, doc));
    }
    if (!doc.path("passed").asBoolean()) {
      throw new IllegalStateException("job " + job + ": a floor is too high, see above");
    }
  }

  /** One row for every day with an alert and every detector of the job. */
  static ObjectNode check(JobResults results, long job) {
    Scope scope =
        results
            .scope(job)
            .orElseThrow(() -> new IllegalArgumentException("there is no scored job " + job));
    ObjectNode doc = new ObjectMapper().createObjectNode().put("kind", KIND).put("job_id", job);
    doc.put("detectors", scope.detectors()).put("places", PLACES);
    ArrayNode days = doc.putArray("days");
    List<DayDomains> found = results.domains(job);
    boolean passed = true;
    for (var day : found.stream().map(DayDomains::day).distinct().toList()) {
      for (String detector : scope.detectors().split(",", -1)) {
        String name = detector.replaceFirst(":.*", "");
        short id = Objects.requireNonNull(Detectors.NAMES.get(name));
        long domains =
            found.stream()
                .filter(f -> f.detector() == id && Objects.equals(f.day(), day))
                .mapToLong(DayDomains::domains)
                .sum();
        String result = result(detector, domains);
        passed &= !result.equals(TOO_HIGH);
        days.addObject()
            .put("day", String.valueOf(day))
            .put("detector", name)
            .put("domains", domains)
            .put("result", result);
      }
    }
    return doc.put("passed", passed && !found.isEmpty());
  }

  static final String TOO_HIGH = "replay this day with a lower floor";

  /** dnstwist has no floor, and that of FirstCert is frozen: a quiet day, docs/eval_rules.md. */
  private static String result(String detector, long domains) {
    if (domains >= PLACES) {
      return "enough";
    }
    return detector.contains(":") ? TOO_HIGH : "fewer, but nothing is below a floor that can move";
  }
}
