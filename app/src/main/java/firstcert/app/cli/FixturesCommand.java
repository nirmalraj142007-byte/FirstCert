package firstcert.app.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.app.cli.CtSupport.EntryRange;
import firstcert.app.config.Config;
import firstcert.app.fixtures.DamagedTiles;
import firstcert.app.fixtures.LogCopier;
import firstcert.app.fixtures.SavedLog;
import firstcert.app.pipeline.LogAccess;
import firstcert.app.results.ResultFiles;
import firstcert.app.results.RunInfo;
import firstcert.ct.LogFiles;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileClient;
import firstcert.ct.TilePath;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.LongStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code fixtures fetch}: copies the tiles of a time range and the checkpoint of a log, as the log
 * sends them, for {@link FixtureLogServer}. Run again after an interruption it goes on with what is
 * missing. The range is searched once and kept in {@code <out>/range.json}. At the end it adds the
 * hash tiles that prove the data tiles with the saved checkpoint; {@code fixtures hash-tiles} does
 * only that, for a directory that holds the rest. {@code fixtures corrupt} writes broken copies of
 * three saved tiles ({@link DamagedTiles}).
 */
final class FixturesCommand {
  private static final Logger LOG = LoggerFactory.getLogger(FixturesCommand.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  /** Tiles spread over the range that are copied first, to estimate the size of the rest. */
  private static final int SAMPLE = 16;

  /** What the estimate leaves free on the disk. */
  private static final long SPARE_BYTES = 5_000_000_000L;

  private FixturesCommand() {}

  static void run(List<String> args, PrintStream out) {
    String command = args.isEmpty() ? "" : args.getFirst();
    if (!Set.of("fetch", "hash-tiles", "corrupt").contains(command)) {
      throw new Args.UsageException("fixtures needs a subcommand: fetch | hash-tiles | corrupt");
    }
    Args a = Args.parse(args.subList(1, args.size()), Set.of());
    if (command.equals("corrupt")) {
      corrupt(a, out);
      return;
    }
    LogInfo log =
        LogList.byName(
            CtSupport.loadLogList(a.get("log-list", CtSupport.DEFAULT_LOG_LIST)),
            a.required("log"));
    Path dir = Path.of(a.get("out", "fixtures/slice/" + log.name()));
    if (!dir.endsWith(log.name())) {
      throw new Args.UsageException("--out must end with the name of the log, " + log.name());
    }
    try {
      if (command.equals("fetch")) {
        fetch(a, log, dir, CtSupport.requests(a), out);
      } else {
        TileClient client = CtSupport.tileClient();
        LogCopier copier = new LogCopier(client, CtSupport.access(client), log, new SavedLog(dir));
        hashTiles(copier, a.index("from-tile"), a.index("to-tile"), out);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("fixtures fetch failed", e);
    }
  }

  /** {@code --from}: three tiles as files, {@code <dir>/<log name>/tile/data/...}. */
  private static void corrupt(Args a, PrintStream out) {
    Path dir = Path.of(a.required("out"));
    Path log = null;
    List<Long> tiles = new ArrayList<>();
    for (String file : a.required("from").split(",", -1)) {
      int at = file.lastIndexOf("/tile/data/");
      Optional<TilePath> tile = at <= 0 ? Optional.empty() : TilePath.parse(file.substring(at + 1));
      if (tile.isEmpty() || tile.get().width() != TileClient.FULL_WIDTH) {
        throw new Args.UsageException(
            "--from needs full tiles like <dir>/<log name>/tile/data/x001/234, got " + file);
      }
      Path of = Path.of(file.substring(0, at));
      if (log != null && !log.equals(of)) {
        throw new Args.UsageException("--from names tiles of two logs: " + log + " and " + of);
      }
      log = of;
      tiles.add(tile.get().index());
    }
    if (log == null || tiles.size() != DamagedTiles.Damage.values().length) {
      throw new Args.UsageException("--from needs three tiles, separated by commas");
    }
    if (dir.toAbsolutePath().normalize().equals(log.toAbsolutePath().normalize().getParent())) {
      throw new Args.UsageException("--out holds the tiles themselves: " + dir);
    }
    try {
      DamagedTiles.write(new SavedLog(log), tiles, dir);
    } catch (IOException e) {
      throw new UncheckedIOException("fixtures corrupt failed", e);
    }
    out.println("expected\t" + dir.resolve(DamagedTiles.EXPECTED));
  }

  private static void fetch(Args a, LogInfo log, Path dir, int threads, PrintStream out)
      throws IOException {
    TileClient client = CtSupport.tileClient();
    SavedLog saved = new SavedLog(dir);
    LogAccess access = CtSupport.access(client);
    EntryRange range = savedRange(a, client, access, log, saved);
    long from = range.firstTile();
    long to = range.endTile();
    LogCopier copier = new LogCopier(client, access, log, saved);
    requireSpace(copier, dir, from, to);
    LogCopier.Result r = copier.copy(from, to, threads);
    out.println("log\t" + log.name());
    out.println("first tile\t" + from);
    out.println("end tile (exclusive)\t" + to);
    out.println("tiles\t" + r.tiles() + " (" + r.fetched() + " in this run)");
    out.println("entries\t" + r.tiles() * TileClient.FULL_WIDTH);
    out.printf(Locale.ROOT, "size\t%.2f GB%n", r.bytes() / 1e9);
    hashTiles(copier, from, to, out);
  }

  private static void hashTiles(LogCopier copier, long from, long to, PrintStream out)
      throws IOException {
    int fetched = copier.copyHashTiles(from, to);
    out.println("hash tiles fetched in this run\t" + fetched);
    out.println("proven by the signed checkpoint\t" + (to - from) + " tiles");
  }

  /** Copies some tiles of the range and refuses to go on if the rest may not fit on the disk. */
  private static void requireSpace(LogCopier copier, Path dir, long from, long to)
      throws IOException {
    long tiles = to - from;
    int sample = (int) Math.min(SAMPLE, tiles);
    copier.copy(LongStream.range(0, sample).map(i -> from + tiles * i / sample).boxed().toList());
    LogCopier.Result there = copier.size(from, to);
    long rest = there.bytes() / there.tiles() * (tiles - there.tiles());
    long free = Files.getFileStore(dir).getUsableSpace();
    LOG.info(
        "{} of {} tiles are there, the rest needs about {} MB, {} MB are free",
        there.tiles(),
        tiles,
        rest / 1_000_000,
        free / 1_000_000);
    if (rest + SPARE_BYTES > free) {
      throw new IOException(
          "not enough disk space: about " + rest + " bytes to fetch, " + free + " free");
    }
  }

  /** The checkpoint is saved before the range, so that the range tells that both are there. */
  private static EntryRange savedRange(
      Args a, TileClient client, LogAccess access, LogInfo log, SavedLog saved) throws IOException {
    String from = CtSupport.time(a, "from").toString();
    String to = CtSupport.time(a, "to").toString();
    Path file = saved.dir().resolve("range.json");
    if (Files.exists(file)) {
      JsonNode kept = JSON.readTree(file.toFile());
      if (!kept.path("from").asText().equals(from) || !kept.path("to").asText().equals(to)) {
        throw new Args.UsageException(saved.dir() + " holds another time range");
      }
      return new EntryRange(
          kept.path("first_entry").longValue(), kept.path("end_entry").longValue());
    }
    TileClient.Body checkpoint =
        access.call(log, TileClient.CHECKPOINT, () -> client.fetch(log, TileClient.CHECKPOINT));
    LogFiles fetched = (l, path) -> checkpoint.content();
    long treeSize = fetched.checkpoint(log).treeSize();
    EntryRange range = CtSupport.range(treeSize, CtSupport.tiles(access, client), log, a);
    saved.write(TileClient.CHECKPOINT, checkpoint);
    RunInfo run = RunInfo.create(Config.fromEnv(System.getenv()));
    ObjectNode fields =
        JSON.createObjectNode()
            .put("log", log.name())
            .put("from", from)
            .put("to", to)
            .put("first_entry", range.from())
            .put("end_entry", range.to())
            .put("first_tile", range.firstTile())
            .put("end_tile", range.endTile())
            .put("tree_size", treeSize);
    Path written = ResultFiles.write(saved.dir(), run.runId() + ".range.json", run, fields);
    Files.move(written, file);
    return range;
  }
}
