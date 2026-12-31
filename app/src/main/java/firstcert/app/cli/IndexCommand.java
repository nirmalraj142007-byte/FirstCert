package firstcert.app.cli;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.IndexFile;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code index build}: writes the private index file of a watchlist. With {@code --if-missing}, a
 * file of the same watchlist that is there already is kept. Several workers may share one file, but
 * only one process may build it, before they start.
 */
final class IndexCommand {
  private static final Logger LOG = LoggerFactory.getLogger(IndexCommand.class);

  private IndexCommand() {}

  static void run(List<String> args, PrintStream out) {
    if (args.isEmpty() || !args.getFirst().equals("build")) {
      throw new Args.UsageException("expected 'index build'");
    }
    Args a = Args.parse(args.subList(1, args.size()), Set.of("if-missing"));
    Path json = Path.of(a.required("watchlist"));
    Path dir = Path.of(a.required("out"));

    if (a.flag("if-missing")) {
      ApiCommand.index(json, dir);
      out.println("file\t" + ApiCommand.indexFile(json, dir));
      return;
    }

    long t0 = System.nanoTime();
    Watchlist w = Watchlist.load(json);
    long t1 = System.nanoTime();
    BrandIndex index = BrandIndex.build(w, TrancoList.read(w.trancoFile(json)));
    long t2 = System.nanoTime();
    Runtime rt = Runtime.getRuntime();
    System.gc();
    long heap = rt.totalMemory() - rt.freeMemory();
    // Never log the hash base or the SipHash keys.
    LOG.info(
        "index built: brands={} watchlist_load_ms={} index_build_ms={} heap_after_mib={}",
        w.brands().size(),
        ms(t1 - t0),
        ms(t2 - t1),
        heap >> 20);

    Path file = dir.resolve(json.getFileName().toString().replaceFirst("\\.json$", "") + ".fcix");
    IndexFile.write(index, file);
    out.println("file\t" + file);
    out.println("brands\t" + w.brands().size());
    out.println("index build ms\t" + ms(t2 - t1));
    BrandIndex.Stats s = index.stats();
    out.println("distinct delete-keys\t" + s.deleteKeys());
    out.println("shared delete-keys\t" + s.sharedDeleteKeys());
    out.println("delete-key table capacity\t" + s.tableCapacity());
    out.println(String.format(Locale.ROOT, "delete-key load factor\t%.3f", s.loadFactor()));
    out.println("containment bytes\t" + s.containmentBytes());
    out.println("delete-key table bytes\t" + s.deleteTableBytes());
    out.println("delete-key posting bytes\t" + s.deletePostingBytes());
    out.println("tranco bytes\t" + s.trancoBytes());
    out.println("index bytes\t" + s.totalBytes());
  }

  private static double ms(long nanos) {
    return Math.round(nanos / 1e4) / 100.0;
  }
}
