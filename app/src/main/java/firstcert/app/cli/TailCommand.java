package firstcert.app.cli;

import firstcert.ct.Checkpoint;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogEntry;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import java.io.PrintStream;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@code tail --once --log <name>}: prints the newest full data tile, one line per entry. */
final class TailCommand {
  private static final Logger LOG = LoggerFactory.getLogger(TailCommand.class);

  private TailCommand() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of("once"));
    if (!a.flag("once")) {
      throw new Args.UsageException("only 'tail --once' exists so far");
    }
    LogInfo log =
        LogList.byName(
            CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST)),
            a.required("log"));
    TileClient client = CtSupport.tileClient();
    Checkpoint cp = client.fetchCheckpoint(log);
    long fullTiles = cp.treeSize() / TileClient.FULL_WIDTH;
    if (fullTiles == 0) {
      throw new IllegalStateException(log.name() + " has no full tile yet");
    }
    long tile = fullTiles - 1;
    byte[] data = client.fetchDataTile(log, tile, TileClient.FULL_WIDTH);
    DecodedTile d = LeafDecoder.decode(data, tile * TileClient.FULL_WIDTH);
    for (LogEntry e : d.entries()) {
      out.println(
          e.index() + "\t" + Instant.ofEpochMilli(e.timestampMillis()) + "\t" + e.type().name());
    }
    if (!d.rejected().isEmpty()) {
      LOG.warn("tile {} of {}: rejected {}", tile, log.name(), d.rejected());
    }
  }
}
