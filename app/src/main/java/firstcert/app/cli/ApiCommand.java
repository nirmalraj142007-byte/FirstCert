package firstcert.app.cli;

import firstcert.app.api.ApiServer;
import firstcert.app.config.Config;
import firstcert.app.db.Db;
import firstcert.core.match.BrandIndex;
import firstcert.core.match.IndexCorruptException;
import firstcert.core.match.IndexFile;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@code api}: serves the alerts API and the web app until the process is stopped. */
final class ApiCommand {
  private static final Logger LOG = LoggerFactory.getLogger(ApiCommand.class);
  private static final Duration CONNECTION_WAIT = Duration.ofSeconds(3);

  private ApiCommand() {}

  static void run(List<String> args) {
    Args a = Args.parse(args, Set.of());
    Config config = Config.fromEnv(System.getenv());
    // Before the server starts: a server that answers is one that is ready.
    BrandIndex index =
        index(
            Path.of(a.get("watchlist", WatchlistCommand.DEFAULT_WATCHLIST)),
            Path.of(config.indexDir()));
    Db db = Db.open(config, true, CONNECTION_WAIT);
    ApiServer server = ApiServer.start(config, db, () -> Optional.of(index));
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(() -> {
              server.stop();
              db.close();
            }));
    try {
      new CountDownLatch(1).await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * The index of the watchlist: read from the index directory, or built and written there if it is
   * absent, has another format version or was built from another watchlist.
   */
  static BrandIndex index(Path json, Path dir) {
    Path file = indexFile(json, dir);
    Watchlist w = Watchlist.load(json);
    if (Files.exists(file)) {
      BrandIndex stored = readIfCurrent(file);
      if (stored != null) {
        if (Arrays.equals(stored.watchlist().sha256(), w.sha256())) {
          LOG.info("index read from {}", file);
          return stored;
        }
        LOG.warn("{} was built from another watchlist, building it again", file);
      }
    }
    BrandIndex index = BrandIndex.build(w, TrancoList.read(w.trancoFile(json)));
    IndexFile.write(index, file);
    LOG.info("index built and written to {}", file);
    return index;
  }

  /** Where {@link #index} keeps the index of a watchlist. */
  static Path indexFile(Path json, Path dir) {
    String name = String.valueOf(json.getFileName()).replaceFirst("\\.json$", "");
    return dir.resolve(name + ".fcix");
  }

  /** Null for a file of another format version, which an update of FirstCert leaves behind. */
  private static @Nullable BrandIndex readIfCurrent(Path file) {
    try {
      return IndexFile.read(file);
    } catch (IndexCorruptException e) {
      if (e.reason() != IndexCorruptException.Reason.BAD_VERSION) {
        throw e;
      }
      LOG.warn("building the index again: {}", e.getMessage());
      return null;
    }
  }
}
