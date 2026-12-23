package firstcert.app.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliTest {

  @Test
  void argsParsesValuesAndSwitches() {
    Args a = Args.parse(List.of("--once", "--log", "x", "--minutes", "5"), Set.of("once"));
    assertTrue(a.flag("once"));
    assertEquals("x", a.required("log"));
    assertEquals(5, a.integer("minutes", 60));
    assertEquals(60, a.integer("absent", 60));
  }

  @Test
  void argsRejectsBadShapes() {
    assertThrows(Args.UsageException.class, () -> Args.parse(List.of("x"), Set.of()));
    assertThrows(Args.UsageException.class, () -> Args.parse(List.of("--log"), Set.of()));
    assertThrows(
        Args.UsageException.class,
        () -> Args.parse(List.of("--minutes", "many"), Set.of()).integer("minutes", 1));
  }

  @Test
  void candidatesTableListsUsableLogsAtTheDate() {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    LogsCommand.run(
        List.of("candidates", "--at", "2027-03-19", "--log-list", "../data/ct/log_list.json"),
        new PrintStream(buf, true, StandardCharsets.UTF_8));
    String out = buf.toString(StandardCharsets.UTF_8);
    assertTrue(out.startsWith("NAME"));
    assertTrue(out.contains("sycamore2027h1"));
    assertTrue(out.contains("usable at 2027-03-19T00:00:00Z"));
    assertTrue(!out.contains("monument2027h1"), "Sectigo Monument is only qualified");
  }

  @Test
  void indexBuildThenMatch(@TempDir Path dir) {
    String built =
        run(out ->
            IndexCommand.run(
                List.of(
                    "build",
                    "--watchlist",
                    "../data/watchlist/watchlist-v0.json",
                    "--out",
                    dir.toString()),
                out));
    assertTrue(built.contains("brands\t10000"), built);
    String index = dir.resolve("watchlist-v0.fcix").toString();
    assertTrue(
        match("login-paypal-secure.com", index)
            .startsWith("EXACT\tpaypal\tlogin-paypal-secure\t6-12\t"));
    assertTrue(match("xn--pypal-4ve.com", index).startsWith("EXACT\tpaypal\tpaypal\t0-6\t"));
    assertEquals("NO_MATCH\tpaypal.com\tis on the Tranco list\n", match("paypal.com", index));
    assertEquals("REJECTED\tINVALID_SYNTAX\n", match("a b.com", index));
    assertThrows(Args.UsageException.class, () -> match("--index", index));
  }

  private static String match(String name, String index) {
    return run(out -> MatchCommand.run(List.of(name, "--index", index), out));
  }

  private static String run(Consumer<PrintStream> command) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    command.accept(new PrintStream(buf, true, StandardCharsets.UTF_8));
    return buf.toString(StandardCharsets.UTF_8);
  }
}
