package firstcert.app.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.app.config.Config;
import firstcert.app.db.Db;
import firstcert.app.db.JobResults;
import firstcert.app.db.JobResults.Audit;
import firstcert.app.db.JobResults.Difference;
import firstcert.app.db.JobResults.Digest;
import firstcert.app.db.JobResults.Scope;
import firstcert.app.results.ResultFiles;
import firstcert.app.results.RunInfo;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * {@code digest}: one hash over the keys of all alerts of a job, and whether all of its entries are
 * accounted for. {@code --save} keeps it as a reference in {@code results/raw/reference/}; {@code
 * --reference <file>} compares the job with one, which needs the reference's job in the database.
 */
final class DigestCli {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String KIND = "reference";

  private DigestCli() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of("save"));
    long job = a.index("job");
    Config config = Config.fromEnv(System.getenv());
    try (Db db = Db.open(config, false)) {
      run(new JobResults(db), a, job, RunInfo.create(config), out);
    }
  }

  static void run(JobResults results, Args a, long job, RunInfo run, PrintStream out) {
    Scope scope = scope(results, job);
    Digest digest = results.digest(job);
    Audit audit = results.audit(job);
    out.println("job\t" + job);
    out.println("digest\t" + digest.hex());
    out.println("alerts\t" + digest.alerts());
    out.println("units\t" + audit.units());
    out.println("open_units\t" + audit.openUnits());
    out.println("bad_audits\t" + audit.badAudits());
    out.println("entries\t" + audit.entries());
    out.println("processed\t" + audit.processed());
    out.println("rejected\t" + audit.rejected());
    out.println("audit_ok\t" + audit.ok());
    if (a.get("reference") != null) {
      compare(results, Path.of(a.required("reference")), job, scope, digest, out);
    }
    if (a.flag("save")) {
      if (!audit.ok()) {
        throw new IllegalArgumentException(
            "job " + job + " is not complete and cannot be a reference: " + audit);
      }
      Path dir = Path.of(a.get("out", ResultFiles.RAW.resolve(KIND).toString()));
      out.println(
          "saved\t"
              + ResultFiles.write(
                  dir, run.runId() + ".json", run, document(job, scope, digest, audit)));
    }
  }

  private static Scope scope(JobResults results, long job) {
    return results
        .scope(job)
        .orElseThrow(() -> new IllegalArgumentException("there is no scored job " + job));
  }

  private static ObjectNode document(long job, Scope scope, Digest digest, Audit audit) {
    ObjectNode doc = JSON.createObjectNode().put("kind", KIND).put("job_id", job);
    doc.set("range", JSON.valueToTree(scope.ranges()));
    return doc.put("entries", audit.entries())
        .put("processed", audit.processed())
        .put("rejected", audit.rejected())
        .put("watchlist_sha256", scope.watchlistSha256())
        .put("scorer_sha256", scope.scorerSha256())
        .put("detectors", scope.detectors())
        .put("alerts", digest.alerts())
        .put("digest", digest.hex());
  }

  private static void compare(
      JobResults results, Path file, long job, Scope scope, Digest digest, PrintStream out) {
    JsonNode saved;
    try {
      saved = JSON.readTree(file.toFile());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the reference " + file, e);
    }
    long reference = saved.path("job_id").longValue();
    String expected = saved.path("digest").asText();
    if (!scope(results, reference).equals(scope)) {
      throw new IllegalArgumentException(
          "the reference is of another range, watchlist, scorer or detectors: " + file);
    }
    if (!results.digest(reference).hex().equals(expected)) {
      throw new IllegalArgumentException(
          "job " + reference + " in this database is not the one of the reference " + file);
    }
    Difference d = results.compare(reference, job);
    out.println("reference_job\t" + reference);
    out.println("digest_match\t" + digest.hex().equals(expected));
    out.println("missing_keys\t" + d.missing());
    out.println("extra_keys\t" + d.extra());
    out.println("changed_alerts\t" + d.changed());
  }
}
