package firstcert.app.results;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * The one place that writes results files, under {@code results/raw/<kind>/}: every one says which
 * run, environment and commit it comes from, and is there completely or not at all.
 */
public final class ResultFiles {
  /** From the root of the repository. */
  public static final Path RAW = Path.of("results/raw");

  private static final ObjectMapper JSON =
      new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  private ResultFiles() {}

  /** Writes {@code results/raw/<kind>/<run_id>.json}. */
  public static Path write(String kind, RunInfo run, ObjectNode fields) {
    return write(RAW.resolve(kind), run.runId() + ".json", run, fields);
  }

  /**
   * Writes a file whose name holds the run id. {@code run_id}, {@code env} and {@code git_sha} come
   * first in it.
   *
   * @param fields the results, without those three
   */
  public static Path write(Path dir, String name, RunInfo run, ObjectNode fields) {
    if (!name.contains(run.runId())) {
      throw new IllegalArgumentException("the name of a results file needs its run id: " + name);
    }
    ObjectNode doc =
        JSON.createObjectNode()
            .put("run_id", run.runId())
            .put("env", run.env())
            .put("git_sha", run.gitSha());
    fields
        .properties()
        .forEach(f -> {
          if (doc.has(f.getKey())) {
            throw new IllegalArgumentException("results must not set " + f.getKey());
          }
          doc.set(f.getKey(), f.getValue());
        });
    try {
      return write(dir, name, JSON.writeValueAsBytes(doc));
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("not JSON", e);
    }
  }

  /**
   * Writes {@code <dir>/<run_id>.csv}. {@code run_id}, {@code env} and {@code git_sha} are the last
   * three columns.
   *
   * @param rows lines without those three
   */
  public static Path writeCsv(Path dir, RunInfo run, String header, List<String> rows) {
    StringBuilder text = new StringBuilder(header + ",run_id,env,git_sha\n");
    String origin = "," + run.runId() + "," + run.env() + "," + run.gitSha() + "\n";
    rows.forEach(row -> text.append(row).append(origin));
    return write(dir, run.runId() + ".csv", text.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static Path write(Path dir, String name, byte[] content) {
    Path file = dir.resolve(name);
    Path tmp = dir.resolve(name + ".tmp");
    try {
      Files.createDirectories(dir);
      Files.write(tmp, content);
      Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write " + file, e);
    }
    return file;
  }
}
