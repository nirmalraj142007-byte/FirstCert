package firstcert.app.api;

import com.fasterxml.jackson.databind.JsonNode;
import firstcert.app.db.ClusterQueries.JobRow;
import firstcert.app.db.ClusterQueries.UnitRow;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The published kill tests ({@code failure.json}): which job had the alerts of the reference. */
final class KillTests {
  private static final Logger LOG = LoggerFactory.getLogger(KillTests.class);
  private static final DateTimeFormatter RUN_TIME =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

  private record Range(long from, long to) {}

  private record Run(
      long job, String env, Instant at, Map<String, Range> ranges, boolean digestMatch) {}

  private final List<Run> runs;

  private KillTests(List<Run> runs) {
    this.runs = runs;
  }

  /** Without the file, or with one that cannot be read, no job counts as compared. */
  static KillTests read(Path file) {
    List<Run> runs = new ArrayList<>();
    if (Files.isRegularFile(file)) {
      try {
        for (JsonNode r : Responses.MAPPER.readTree(file.toFile()).path("runs")) {
          if (r.path("kind").asText().equals("node_kill")) {
            runs.add(run(r));
          }
        }
      } catch (IOException | RuntimeException e) {
        LOG.warn("no kill tests: cannot read {}", file, e);
        runs.clear();
      }
    }
    return new KillTests(List.copyOf(runs));
  }

  private static Run run(JsonNode r) {
    Map<String, Range> ranges = new TreeMap<>();
    for (JsonNode x : r.required("range")) {
      ranges.put(
          x.required("log").asText(),
          new Range(x.required("from").asLong(), x.required("to").asLong()));
    }
    String time = r.required("run_id").asText().substring(0, 16);
    return new Run(
        r.required("job_id").asLong(),
        r.required("env").asText(),
        LocalDateTime.parse(time, RUN_TIME).toInstant(ZoneOffset.UTC),
        ranges,
        r.required("digest_match").asBoolean());
  }

  /**
   * Whether the alerts of the job were those of the reference; null if no kill test says so. Job
   * ids begin again in every new database, so the id alone is not enough: the environment and the
   * entries must be the same, and the test must be from after the end of the job.
   */
  @Nullable Boolean digestMatch(JobRow job) {
    Instant finished = job.finishedAt();
    if (finished == null) {
      return null;
    }
    Map<String, Range> ranges = new TreeMap<>();
    for (UnitRow u : job.units()) {
      ranges.merge(
          u.log(),
          new Range(u.start(), u.end()),
          (a, b) -> new Range(Math.min(a.from(), b.from()), Math.max(a.to(), b.to())));
    }
    Boolean match = null;
    for (Run r : runs) { // ordered by time, so the newest one decides
      if (r.job() == job.id()
          && r.env().equals(job.env())
          && !r.at().isBefore(finished.truncatedTo(ChronoUnit.SECONDS))
          && r.ranges().equals(ranges)) {
        match = r.digestMatch();
      }
    }
    return match;
  }
}
