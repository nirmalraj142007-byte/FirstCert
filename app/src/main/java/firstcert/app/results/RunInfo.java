package firstcert.app.results;

import firstcert.app.config.Config;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

/** Provenance every results file carries: env, git_sha, run_id. */
public record RunInfo(String runId, String env, String gitSha) {
  private static final DateTimeFormatter RUN_ID_TIME =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

  /** A new run id ({@code 20261221T110500Z-1a2b3c}) with env and git SHA from config or git. */
  public static RunInfo create(Config config) {
    byte[] rnd = new byte[3];
    new SecureRandom().nextBytes(rnd);
    String runId = RUN_ID_TIME.format(Instant.now()) + "-" + HexFormat.of().formatHex(rnd);
    String sha = config.gitSha().isEmpty() ? fromGit() : config.gitSha();
    return new RunInfo(runId, config.env(), sha);
  }

  /** {@code git rev-parse HEAD}, with "-dirty" for uncommitted changes, or "unknown". */
  static String fromGit() {
    String head = git("rev-parse", "HEAD");
    if (head.isEmpty()) {
      return "unknown";
    }
    return git("status", "--porcelain", "--untracked-files=no").isEmpty() ? head : head + "-dirty";
  }

  /** The commit checked out in another directory, or "unknown". */
  public static String headOf(Path checkout) {
    String head = git("-C", checkout.toString(), "rev-parse", "HEAD");
    return head.isEmpty() ? "unknown" : head;
  }

  private static String git(String... args) {
    String[] cmd = new String[args.length + 1];
    cmd[0] = "git";
    System.arraycopy(args, 0, cmd, 1, args.length);
    try {
      Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      String out;
      try (InputStream in = p.getInputStream()) {
        out = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
      }
      if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) {
        return "";
      }
      return out;
    } catch (IOException e) {
      return "";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "";
    }
  }
}
