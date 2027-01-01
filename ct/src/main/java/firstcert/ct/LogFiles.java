package firstcert.ct;

import firstcert.ct.LogList.LogInfo;
import java.nio.charset.StandardCharsets;
import java.util.function.UnaryOperator;

/** Checkpoints and hash tiles of logs, from the logs themselves or from a copy. */
@FunctionalInterface
public interface LogFiles {
  /**
   * The uncompressed content of {@code <monitoring prefix>/<path>}.
   *
   * @throws CtFetchException if it cannot be read
   */
  byte[] read(LogInfo log, String path);

  /**
   * The current checkpoint.
   *
   * @throws MalformedCheckpointException if it is not one
   * @throws CheckpointInvalidException if the log has not signed it
   */
  default VerifiedCheckpoint checkpoint(LogInfo log) {
    String note = new String(read(log, TileClient.CHECKPOINT), StandardCharsets.UTF_8);
    return CheckpointVerifier.verify(Checkpoint.parse(note), log);
  }

  /** Over HTTP. */
  static LogFiles of(TileClient client) {
    return of(client, UnaryOperator.identity());
  }

  /**
   * Over HTTP from other servers than the logs' own.
   *
   * @param server gives a log the address where it is read
   */
  static LogFiles of(TileClient client, UnaryOperator<LogInfo> server) {
    return (log, path) -> client.fetch(server.apply(log), path).content();
  }
}
