package firstcert.app.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.app.fixtures.FixtureServer;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.ct.CheckpointInvalidException;
import firstcert.ct.CheckpointInvalidException.Reason;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Commands that use a checkpoint stop when the log has not signed it. */
class BadCheckpointTest {
  @Test
  void noCommandGoesOnWithAForgedCheckpoint(@TempDir Path dir) throws Exception {
    Path log = Files.createDirectories(dir.resolve("sycamore2027h1"));
    String note = Files.readString(PipelineFixtures.ROOT.resolve("sycamore2027h1/checkpoint"));
    Files.writeString(log.resolve("checkpoint"), note.replace("1945694849", "1945694850"));
    try (FixtureServer server = FixtureServer.start(dir, 0)) {
      Path list = dir.resolve("list.json");
      Files.writeString(
          list,
          Files.readString(Path.of("../data/ct/log_list.json"))
              .replace(
                  PipelineFixtures.LOG.monitoringPrefix().toString(),
                  "http://localhost:" + server.port() + "/sycamore2027h1/"));
      String file = list.toString();
      PrintStream out = new PrintStream(OutputStream.nullOutputStream());
      assertRefused(() ->
          LogsCommand.run(
              List.of(
                  "range",
                  "--log",
                  "sycamore2027h1",
                  "--log-list",
                  file,
                  "--from",
                  "2026-12-21",
                  "--to",
                  "2026-12-22"),
              out));
      assertRefused(() ->
          TailCommand.run(List.of("--once", "--log", "sycamore2027h1", "--log-list", file), out));
      assertRefused(() ->
          FixturesCommand.run(
              List.of(
                  "fetch",
                  "--log",
                  "sycamore2027h1",
                  "--log-list",
                  file,
                  "--from",
                  "2026-12-21",
                  "--to",
                  "2026-12-22",
                  "--out",
                  dir.resolve("out/sycamore2027h1").toString()),
              out));
      assertRefused(() ->
          LogsCommand.run(
              List.of(
                  "growth",
                  "--logs",
                  "sycamore2027h1",
                  "--log-list",
                  file,
                  "--minutes",
                  "1",
                  "--out",
                  dir.resolve("growth").toString()),
              out));
      assertEquals(0, server.dataTileRequests());
    }
  }

  private static void assertRefused(Runnable command) {
    CheckpointInvalidException e = assertThrows(CheckpointInvalidException.class, command::run);
    assertEquals(Reason.BAD_SIGNATURE, e.reason());
  }
}
