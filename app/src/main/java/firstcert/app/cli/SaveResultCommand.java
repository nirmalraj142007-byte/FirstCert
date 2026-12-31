package firstcert.app.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.app.config.Config;
import firstcert.app.results.ResultFiles;
import firstcert.app.results.RunInfo;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;

/**
 * {@code save-result --kind <kind> [--name <name>]}: stores a JSON object from standard input as
 * {@code results/raw/<kind>/[<name>_]<run_id>.json}, for scripts, which then need not know where
 * env, git_sha and run_id come from.
 */
final class SaveResultCommand {
  private static final ObjectMapper JSON = new ObjectMapper();

  private SaveResultCommand() {}

  static void run(List<String> args, InputStream in, PrintStream out) {
    Args a = Args.parse(args, Set.of());
    String kind = word(a.required("kind"));
    String name = a.get("name") == null ? "" : word(a.required("name")) + "_";
    ObjectNode fields;
    try {
      if (!(JSON.readTree(in) instanceof ObjectNode object)) {
        throw new Args.UsageException("save-result needs a JSON object on standard input");
      }
      fields = object;
    } catch (IOException e) {
      throw new UncheckedIOException("standard input is not JSON", e);
    }
    RunInfo run = RunInfo.create(Config.fromEnv(System.getenv()));
    out.println(
        "saved\t"
            + ResultFiles.write(
                ResultFiles.RAW.resolve(kind), name + run.runId() + ".json", run, fields));
  }

  private static String word(String s) {
    if (!s.matches("[a-z0-9_]+")) {
      throw new Args.UsageException("only a-z, 0-9 and _ are allowed, got " + s);
    }
    return s;
  }
}
