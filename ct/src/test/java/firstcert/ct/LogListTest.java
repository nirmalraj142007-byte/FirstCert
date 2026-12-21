package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.ct.LogList.LogInfo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class LogListTest {
  private static final Instant AT = Instant.parse("2027-03-19T00:00:00Z");

  private static List<LogInfo> committedList() throws IOException {
    // Tests run with the module directory as working directory.
    try (InputStream in = Files.newInputStream(Path.of("../data/ct/log_list.json"))) {
      return LogList.parse(in);
    }
  }

  @Test
  void parsesTiledLogsOfCommittedList() throws IOException {
    List<LogInfo> logs = committedList();
    assertTrue(logs.size() > 20);
    LogInfo syc = LogList.byName(logs, "sycamore2027h1");
    assertEquals("Let's Encrypt", syc.operator());
    assertEquals("usable", syc.state());
    assertEquals(32, syc.logId().length);
    assertTrue(syc.publicKeyDer().length > 32);
    assertEquals(
        "https://mon.sycamore.ct.letsencrypt.org/2027h1/", syc.monitoringPrefix().toString());
    assertEquals(Instant.parse("2026-12-17T00:00:00Z"), syc.temporalStart());
    assertEquals(Instant.parse("2027-06-18T00:00:00Z"), syc.temporalEnd());
    assertTrue(syc.isLetsEncrypt());
  }

  @Test
  void candidatesAreUsableAndCoverTheDate() throws IOException {
    List<LogInfo> c = LogList.candidates(committedList(), AT);
    assertFalse(c.isEmpty());
    for (LogInfo l : c) {
      assertEquals("usable", l.state());
      assertTrue(l.covers(AT));
    }
    assertTrue(c.stream().anyMatch(l -> l.name().equals("sycamore2027h1")));
    assertTrue(c.stream().noneMatch(l -> l.name().equals("sycamore2026h2")));
  }

  @Test
  void unknownNameFails() throws IOException {
    List<LogInfo> logs = committedList();
    assertThrows(IllegalArgumentException.class, () -> LogList.byName(logs, "nope"));
  }
}
