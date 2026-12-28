package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.NameScorer;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;

/**
 * {@code freeze-message}: the message of the tag that {@code make freeze} sets. It names the
 * watchlist, the index file, the scorer and the date. The index file is built if it is missing; its
 * hash is different for every build, because each one has new random keys.
 */
final class FreezeCommand {
  private FreezeCommand() {}

  static void run(List<String> args, PrintStream out) {
    if (!args.isEmpty()) {
      throw new Args.UsageException("freeze-message takes no arguments");
    }
    Path json = Path.of(WatchlistCommand.DEFAULT_WATCHLIST);
    Path dir = Path.of(Config.fromEnv(System.getenv()).indexDir());
    BrandIndex index = ApiCommand.index(json, dir);
    HexFormat hex = HexFormat.of();
    out.println(
        "watchlist "
            + hex.formatHex(index.watchlist().sha256())
            + ", index "
            + hex.formatHex(JobSupport.sha256(ApiCommand.indexFile(json, dir)))
            + ", scorer "
            + NameScorer.load(Path.of(JobSupport.DEFAULT_SCORER), index.watchlist()).sha256()
            + ", "
            + LocalDate.now(ZoneOffset.UTC));
  }
}
