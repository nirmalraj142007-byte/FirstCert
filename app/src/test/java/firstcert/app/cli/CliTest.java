package firstcert.app.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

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
}
