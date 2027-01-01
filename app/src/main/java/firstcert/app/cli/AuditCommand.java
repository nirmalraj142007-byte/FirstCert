package firstcert.app.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.app.config.Config;
import firstcert.app.coord.Auditor;
import firstcert.app.coord.Auditor.Proof;
import firstcert.app.coord.Auditor.Report;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Job;
import firstcert.app.results.ResultFiles;
import firstcert.app.results.RunInfo;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * {@code audit}: proves that a job has processed every entry of its range as the log has it, and
 * prints what it found. With {@code --save} that is also written to {@code results/raw/audit/},
 * whether the job passes or not.
 */
final class AuditCommand {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String KIND = "audit";

  private AuditCommand() {}

  /** Returns whether the job has passed. */
  static boolean run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of("save"));
    long jobId = a.index("job");
    Config config = Config.fromEnv(System.getenv());
    try (Db db = Db.open(config, true)) {
      Job job =
          new JobStore(db)
              .job(jobId)
              .orElseThrow(() -> new IllegalArgumentException("there is no job " + jobId));
      Auditor auditor = new Auditor(db, JobSupport.logSource(a, a.get("source", "http")).files());
      return report(auditor.audit(jobId, JobSupport.logs(a, job)), a, RunInfo.create(config), out);
    }
  }

  static boolean report(Report r, Args a, RunInfo run, PrintStream out) {
    out.println("job\t" + r.jobId());
    for (Proof p : r.proofs()) {
      out.println("log\t" + p.log() + " entries " + p.from() + " to " + p.to() + " (exclusive)");
      out.println(
          "checkpoint\tsize "
              + p.checkpoint().treeSize()
              + ", signature valid, signed at "
              + p.checkpoint().signedAt());
    }
    out.println("units\t" + r.units());
    out.println("gaps\t" + r.gaps());
    out.println("duplicates\t" + r.duplicates());
    out.println("root_ok_units\t" + r.rootOkUnits());
    out.println("tiles\t" + r.tiles().all());
    out.println("tiles_proven\t" + r.tiles().proven());
    out.println("tiles_wrong\t" + r.tiles().wrong());
    out.println("tiles_without_root\t" + r.tiles().withoutRoot());
    out.println("tiles_not_available\t" + r.tiles().notAvailable());
    out.println("alerts\t" + r.digest().alerts());
    out.println("digest\t" + r.digest().hex());
    r.problems().forEach(p -> out.println("problem\t" + p));
    out.println("audit\t" + (r.passed() ? "passed" : "FAILED"));
    if (a.flag("save")) {
      Path dir = Path.of(a.get("out", ResultFiles.RAW.resolve(KIND).toString()));
      out.println("saved\t" + ResultFiles.write(dir, run.runId() + ".json", run, document(r)));
    }
    return r.passed();
  }

  private static ObjectNode document(Report r) {
    ObjectNode doc = JSON.createObjectNode().put("kind", KIND).put("job_id", r.jobId());
    ArrayNode logs = doc.putArray("logs");
    for (Proof p : r.proofs()) {
      logs.addObject()
          .put("log", p.log())
          .put("from", p.from())
          .put("to", p.to())
          .put("tree_size", p.checkpoint().treeSize())
          .put("root_hash", HexFormat.of().formatHex(p.checkpoint().rootHash()))
          .put("signed_at", p.checkpoint().signedAt().toString());
    }
    doc.put("units", r.units())
        .put("gaps", r.gaps())
        .put("duplicates", r.duplicates())
        .put("root_ok_units", r.rootOkUnits())
        .put("tiles", r.tiles().all())
        .put("tiles_proven", r.tiles().proven())
        .put("tiles_wrong", r.tiles().wrong())
        .put("tiles_without_root", r.tiles().withoutRoot())
        .put("tiles_not_available", r.tiles().notAvailable())
        .put("alerts", r.digest().alerts())
        .put("digest", r.digest().hex());
    ArrayNode problems = doc.putArray("problems");
    r.problems().forEach(problems::add);
    return doc.put("passed", r.passed());
  }
}
