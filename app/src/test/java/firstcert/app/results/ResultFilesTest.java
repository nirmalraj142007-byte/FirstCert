package firstcert.app.results;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResultFilesTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final RunInfo RUN =
      new RunInfo("20270101T000000Z-abcdef", "local", "0".repeat(40));

  @Test
  void addsWhereTheResultComesFrom(@TempDir Path dir) throws IOException {
    ObjectNode fields = JSON.createObjectNode().put("alerts", 3);
    Path file = ResultFiles.write(dir.resolve("kind"), "x_" + RUN.runId() + ".json", RUN, fields);
    JsonNode doc = JSON.readTree(file.toFile());
    assertEquals(
        "{\"run_id\":\""
            + RUN.runId()
            + "\",\"env\":\"local\",\"git_sha\":\""
            + RUN.gitSha()
            + "\",\"alerts\":3}",
        doc.toString());
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + ".tmp")));
  }

  @Test
  void everyLineOfACsvSaysWhereItComesFrom(@TempDir Path dir) throws IOException {
    Path file = ResultFiles.writeCsv(dir, RUN, "day,entries", List.of("a,1", "b,2"));
    assertEquals(RUN.runId() + ".csv", file.getFileName().toString());
    String origin = "," + RUN.runId() + ",local," + RUN.gitSha();
    assertEquals(
        List.of("day,entries,run_id,env,git_sha", "a,1" + origin, "b,2" + origin),
        Files.readAllLines(file));
  }

  @Test
  void refusesAnOriginOfItsOwnAndNamesWithoutTheRun(@TempDir Path dir) {
    String name = RUN.runId() + ".json";
    for (String field : new String[] {"run_id", "env", "git_sha"}) {
      ObjectNode fields = JSON.createObjectNode().put(field, "other");
      assertThrows(IllegalArgumentException.class, () -> ResultFiles.write(dir, name, RUN, fields));
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> ResultFiles.write(dir, "latest.json", RUN, JSON.createObjectNode()));
  }
}
