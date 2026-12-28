package firstcert.app.eval;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Lets an evaluation run only with what was frozen before the window: the matcher and scorer, their
 * configuration, the watchlists and the phishing_catcher port must be as in the tag {@value #TAG}.
 */
public final class EvalGuard {
  static final String TAG = "frozen-v1";

  /** From the root of the repository. */
  static final List<String> FROZEN =
      List.of("core/src/main", "config", "data/watchlist", "baselines/phishing-catcher");

  private EvalGuard() {}

  /**
   * Checks the repository of the working directory.
   *
   * @throws NotFrozenException if the tag is missing or a frozen file was changed, added or
   *     deleted, committed or not; the command line then exits with {@link
   *     NotFrozenException#EXIT_CODE}
   */
  public static void requireFrozen() {
    requireFrozen(Path.of(""));
  }

  static void requireFrozen(Path directory) {
    Git top = git(directory, List.of("rev-parse", "--show-toplevel"));
    if (top.exitCode() != 0) {
      throw new NotFrozenException("cannot check the freeze: not in a git repository");
    }
    Path root = Path.of(top.output().strip());
    String tag = "refs/tags/" + TAG;
    if (git(root, List.of("rev-parse", "--verify", "--quiet", tag + "^{commit}")).exitCode() != 0) {
      throw new NotFrozenException("the tag " + TAG + " does not exist: run make freeze first");
    }
    Set<String> changed = new TreeSet<>();
    // The working tree against the tag, so commits after the tag count as well.
    changed.addAll(paths(root, "diff", "--name-only", "--no-renames", "-z", tag));
    // diff does not see new files that were never added. Ignored ones, such as build/, are fine.
    changed.addAll(paths(root, "ls-files", "--others", "--exclude-standard", "-z"));
    if (!changed.isEmpty()) {
      throw new NotFrozenException(
          "changed since " + TAG + ", evaluation refused: " + String.join(", ", changed));
    }
  }

  private static List<String> paths(Path root, String... command) {
    List<String> args = new ArrayList<>(List.of(command));
    args.add("--");
    args.addAll(FROZEN);
    Git result = git(root, args);
    if (result.exitCode() != 0) {
      throw new NotFrozenException("cannot check the freeze: git " + command[0] + " failed");
    }
    return Arrays.stream(result.output().split("\0", -1)).filter(p -> !p.isEmpty()).toList();
  }

  private record Git(int exitCode, String output) {}

  private static Git git(Path directory, List<String> args) {
    List<String> command =
        new ArrayList<>(List.of("git", "-C", directory.toAbsolutePath().toString()));
    command.addAll(args);
    try {
      Process p =
          new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
      try (InputStream in = p.getInputStream()) {
        String output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        return new Git(p.waitFor(), output);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot run git", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    }
  }
}
