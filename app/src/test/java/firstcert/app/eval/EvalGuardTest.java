package firstcert.app.eval;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs real git in a repository of its own. */
class EvalGuardTest {
  @TempDir Path repo;

  @BeforeEach
  void frozenRepository() throws Exception {
    git("init", "-q");
    for (String dir : EvalGuard.FROZEN) {
      write(dir + "/file.txt", "frozen");
    }
    write("docs/STATE.md", "state");
    write(".gitignore", "build/\n");
    commit();
    git("tag", "-a", EvalGuard.TAG, "-m", "frozen");
  }

  @Test
  void passesOnTheTagAndAfterOtherChanges() throws Exception {
    assertDoesNotThrow(() -> EvalGuard.requireFrozen(repo));
    write("docs/STATE.md", "changed");
    write("app/New.java", "new");
    write("baselines/phishing-catcher/build/out.class", "ignored");
    assertDoesNotThrow(() -> EvalGuard.requireFrozen(repo));
    commit();
    assertDoesNotThrow(() -> EvalGuard.requireFrozen(repo.resolve("docs")));
  }

  @Test
  void refusesEveryFrozenPathThatWasTouched() throws Exception {
    for (String dir : EvalGuard.FROZEN) {
      write(dir + "/file.txt", "touched");
      assertRefused(dir + "/file.txt");
      write(dir + "/file.txt", "frozen");
      assertDoesNotThrow(() -> EvalGuard.requireFrozen(repo));
    }
  }

  @Test
  void refusesCommittedNewAndDeletedFiles() throws Exception {
    write("config/new.txt", "new");
    assertRefused("config/new.txt");
    Files.delete(repo.resolve("data/watchlist/file.txt"));
    assertRefused("config/new.txt, data/watchlist/file.txt");
    commit();
    assertRefused("config/new.txt, data/watchlist/file.txt");
  }

  @Test
  void refusesWithoutTheTag() throws Exception {
    git("tag", "-d", EvalGuard.TAG);
    // A branch of that name proves nothing.
    git("branch", EvalGuard.TAG);
    assertRefused("does not exist");
  }

  @Test
  void refusesOutsideARepository(@TempDir Path elsewhere) {
    NotFrozenException e =
        assertThrows(NotFrozenException.class, () -> EvalGuard.requireFrozen(elsewhere));
    assertEquals("cannot check the freeze: not in a git repository", e.getMessage());
    assertEquals(3, NotFrozenException.EXIT_CODE);
  }

  private void assertRefused(String part) {
    NotFrozenException e =
        assertThrows(NotFrozenException.class, () -> EvalGuard.requireFrozen(repo));
    assertTrue(String.valueOf(e.getMessage()).contains(part), e.getMessage());
  }

  private void write(String path, String text) throws IOException {
    Path file = repo.resolve(path);
    Files.createDirectories(file.getParent());
    Files.writeString(file, text);
  }

  private void commit() throws Exception {
    git("add", "-A");
    git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-q", "-m", "c");
  }

  private void git(String... args) throws Exception {
    List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
    command.addAll(List.of("-c", "user.name=t", "-c", "user.email=t@example.com"));
    command.addAll(List.of(args));
    Process p = new ProcessBuilder(command).inheritIO().start();
    assertEquals(0, p.waitFor(), () -> String.join(" ", command));
  }
}
