package firstcert.app.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import firstcert.app.coord.JobPlanner;
import firstcert.app.coord.Lease;
import firstcert.app.db.JobResults;
import firstcert.app.db.JobStore.LogRange;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.app.pipeline.TestDb;
import firstcert.app.results.RunInfo;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Jobs of two units each on a real PostgreSQL. */
class DigestCliIT {
  private static final int UNIT = JobPlanner.UNIT_ENTRIES;
  private static final RunInfo RUN =
      new RunInfo("20270101T000000Z-abcdef", "local", "0".repeat(40));

  private final JobResults results = new JobResults(TestDb.DB);

  private static AlertCandidate alert(String domain, String name, long index, double score) {
    return new AlertCandidate(
        "log", index, new byte[] {(byte) index}, 0, name, name, domain, null, score);
  }

  private static long job() {
    short log = TestDb.STORE.logId(PipelineFixtures.LOG);
    return JobPlanner.createReplayJob(
        TestDb.DB, TestDb.PROVENANCE, List.of(new LogRange(log, 0, 2L * UNIT)));
  }

  /** A finished job with these alerts, the unit with the higher entries first if told so. */
  private static long finished(boolean backwards, AlertCandidate... alerts) {
    long job = job();
    List<Lease> units = new ArrayList<>();
    units.add(TestDb.LEASES.claim(job, "a").orElseThrow());
    units.add(TestDb.LEASES.claim(job, "b").orElseThrow());
    for (Lease u : backwards ? units.reversed() : units) {
      List<AlertCandidate> own = new ArrayList<>();
      for (AlertCandidate a : alerts) {
        if (a.entryIndex() >= u.startIdx() && a.entryIndex() < u.endIdx()) {
          own.add(a);
        }
      }
      TestDb.LEASES.commit(u, u.startIdx(), u.endIdx(), UNIT, own, List.of(), List.of());
    }
    assertTrue(TestDb.STORE.finishJob(job));
    return job;
  }

  private String digest(long job, String... options) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    DigestCli.run(
        results,
        Args.parse(List.of(options), Set.of("save")),
        job,
        RUN,
        new PrintStream(out, true, StandardCharsets.UTF_8));
    return out.toString(StandardCharsets.UTF_8);
  }

  private static String line(String report, String key) {
    return report.lines().filter(l -> l.startsWith(key + "\t")).findFirst().orElseThrow();
  }

  @Test
  void theOrderOfTheUnitsDoesNotMatterButEveryKeyDoes() {
    AlertCandidate one = alert("one.com", "a.one.com", 1, 5);
    AlertCandidate two = alert("two.com", "two.com", UNIT + 7L, 4);
    JobResults.Digest reference = results.digest(finished(false, one, two));
    assertEquals(2, reference.alerts());
    assertEquals(reference, results.digest(finished(true, one, two)));
    assertTrue(!reference.hex().equals(results.digest(finished(false, one)).hex()));
    AlertCandidate other = alert("two.org", "two.com", UNIT + 7L, 4);
    assertTrue(!reference.hex().equals(results.digest(finished(false, one, other)).hex()));
    // Two alerts of one certificate for two domains are two keys.
    AlertCandidate same = alert("three.com", "three.com", 1, 5);
    assertEquals(3, results.digest(finished(false, one, two, same)).alerts());
  }

  @Test
  void comparesWithASavedReference(@TempDir Path dir) throws Exception {
    AlertCandidate one = alert("one.com", "a.one.com", 1, 5);
    AlertCandidate two = alert("two.com", "two.com", UNIT + 7L, 4);
    long reference = finished(false, one, two);
    digest(reference, "--save", "--out", dir.toString());
    String file = dir.resolve(RUN.runId() + ".json").toString();
    String saved = Files.readString(Path.of(file));
    assertTrue(saved.contains("\"job_id\" : " + reference), saved);
    assertTrue(saved.contains("\"alerts\" : 2"), saved);

    String same = digest(finished(true, one, two), "--reference", file);
    assertEquals("digest_match\ttrue", line(same, "digest_match"));
    assertEquals("missing_keys\t0", line(same, "missing_keys"));
    assertEquals("extra_keys\t0", line(same, "extra_keys"));
    assertEquals("changed_alerts\t0", line(same, "changed_alerts"));
    assertEquals("audit_ok\ttrue", line(same, "audit_ok"));

    // The same keys, but another name for one and another score for the other.
    String changed =
        digest(
            finished(
                false,
                alert("one.com", "b.one.com", 1, 5),
                alert("two.com", "two.com", UNIT + 7L, 4.5)),
            "--reference",
            file);
    assertEquals("digest_match\ttrue", line(changed, "digest_match"));
    assertEquals("changed_alerts\t2", line(changed, "changed_alerts"));

    AlertCandidate three = alert("three.com", "three.com", 2, 5);
    AlertCandidate four = alert("four.com", "four.com", 3, 5);
    String wrong = digest(finished(false, one, three, four), "--reference", file);
    assertEquals("digest_match\tfalse", line(wrong, "digest_match"));
    assertEquals("missing_keys\t1", line(wrong, "missing_keys"));
    assertEquals("extra_keys\t2", line(wrong, "extra_keys"));
  }

  @Test
  void refusesAReferenceThatCannotBeCompared(@TempDir Path dir) throws Exception {
    long reference = finished(false, alert("one.com", "one.com", 1, 5));
    digest(reference, "--save", "--out", dir.toString());
    Path file = dir.resolve(RUN.runId() + ".json");
    // As if the database had been made anew and another job had the same number.
    Path other = dir.resolve("other.json");
    Files.writeString(
        other,
        Files.readString(file)
            .replaceFirst("\"digest\" : \"[0-9a-f]+", "\"digest\" : \"" + "0".repeat(64)));
    long job = finished(false);
    assertThrows(
        IllegalArgumentException.class, () -> digest(job, "--reference", other.toString()));

    short log = TestDb.STORE.logId(PipelineFixtures.LOG);
    long shorter =
        JobPlanner.createReplayJob(
            TestDb.DB, TestDb.PROVENANCE, List.of(new LogRange(log, 0, UNIT)));
    assertThrows(
        IllegalArgumentException.class, () -> digest(shorter, "--reference", file.toString()));
    assertThrows(IllegalArgumentException.class, () -> digest(TestDb.newJob()));
  }

  @Test
  void theAuditFindsOpenUnitsAndWrongCounts(@TempDir Path dir) {
    long job = job();
    Lease first = TestDb.LEASES.claim(job, "a").orElseThrow();
    TestDb.LEASES.commit(first, 0, UNIT, UNIT, List.of(), List.of(), List.of());
    JobResults.Audit open = results.audit(job);
    assertEquals(new JobResults.Audit(2, 1, 1, 2L * UNIT, UNIT, 0), open);
    assertTrue(!open.ok());
    assertThrows(
        IllegalArgumentException.class, () -> digest(job, "--save", "--out", dir.toString()));

    Lease second = TestDb.LEASES.claim(job, "a").orElseThrow();
    TestDb.LEASES.commit(second, UNIT, 2L * UNIT, UNIT - 1, List.of(), List.of(), List.of());
    JobResults.Audit wrong = results.audit(job);
    assertEquals(new JobResults.Audit(2, 0, 1, 2L * UNIT, 2L * UNIT - 1, 0), wrong);
    assertTrue(!wrong.ok());

    assertTrue(results.audit(finished(false)).ok());
  }

  /** A reference from before jobs had detectors is one of FirstCert alone. */
  @Test
  void aReferenceIsOnlyForJobsWithTheSameDetectors(@TempDir Path dir) throws Exception {
    AlertCandidate one = alert("one.com", "one.com", 1, 5);
    long reference = finished(false, one);
    digest(reference, "--save", "--out", dir.toString());
    Path file = dir.resolve(RUN.runId() + ".json");
    String saved = Files.readString(file);
    assertTrue(saved.contains("\"detectors\" : \"firstcert\""), saved);
    Files.writeString(file, saved.replace("\"detectors\" : \"firstcert\",", ""));
    long job = finished(false, one);
    assertEquals(
        "digest_match\ttrue", line(digest(job, "--reference", file.toString()), "digest_match"));
    TestDb.execute("UPDATE jobs SET detectors = 'firstcert,pc:100' WHERE job_id = " + job);
    assertThrows(IllegalArgumentException.class, () -> digest(job, "--reference", file.toString()));
  }

  @Test
  void theFloorCheckNeedsTwoThousandDomainsADay() {
    long job = job();
    String all = "firstcert,pc:100,dnstwist";
    TestDb.execute("UPDATE jobs SET detectors = '" + all + "' WHERE job_id = " + job);
    String rows =
        "INSERT INTO alerts (job_id, detector, leaf_hash, brand_id, registrable, ct_day)"
            + " SELECT %d, 1, 'x', -1, 'd' || n || '.com', '%s' FROM generate_series(1, %d) n";
    TestDb.execute(rows.formatted(job, "2026-12-30", 2_000));
    assertTrue(FloorCheck.check(results, job).path("passed").asBoolean());
    TestDb.execute(rows.formatted(job, "2026-12-31", 1_999).replace("'x'", "'y'"));
    JsonNode check = FloorCheck.check(results, job);
    assertTrue(!check.path("passed").asBoolean());
    assertEquals(6, check.path("days").size());
    assertEquals("enough", check.path("days").get(1).path("result").asText());
    assertEquals(FloorCheck.TOO_HIGH, check.path("days").get(4).path("result").asText());
    assertEquals(1_999, check.path("days").get(4).path("domains").asLong());
    assertTrue(!check.path("days").get(3).path("result").asText().equals(FloorCheck.TOO_HIGH));
  }
}
