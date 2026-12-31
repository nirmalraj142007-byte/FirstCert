package firstcert.app.eval;

import firstcert.ct.CertNames;
import firstcert.ct.CtFetchException;
import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogEntry;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.MalformedEntryException;
import firstcert.ct.TileClient;
import firstcert.ct.TileSource;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Downloads a range of tiles into {@link SliceFile}s of {@value #CHUNK_TILES} tiles. A file gets
 * its final name when it is complete, and complete files are not downloaded again, so an
 * interrupted download goes on where it stopped.
 */
public final class SliceFetcher {
  private static final Logger LOG = LoggerFactory.getLogger(SliceFetcher.class);

  /** Tiles per file; an interruption loses at most one unfinished file per thread. */
  public static final int CHUNK_TILES = 64;

  private final TileSource source;
  private final LogInfo log;
  private final int threads;

  /**
   * A downloader for one log.
   *
   * @param threads tiles fetched at the same time
   */
  public SliceFetcher(TileSource source, LogInfo log, int threads) {
    this.source = source;
    this.log = log;
    this.threads = threads;
  }

  /**
   * What a download did.
   *
   * @param files files of the range, all complete now
   * @param skipped how many of them were there before
   * @param entries entries written in this run
   * @param rejected entries that could not be read in this run
   */
  public record Result(int files, int skipped, long entries, long rejected) {}

  /** The files of tiles {@code from} (inclusive) to {@code to} (exclusive), in order. */
  public static List<Path> files(Path dir, long from, long to) {
    List<Path> files = new ArrayList<>();
    for (long t = from; t < to; t += CHUNK_TILES) {
      files.add(file(dir, t, Math.min(to, t + CHUNK_TILES)));
    }
    return files;
  }

  private static Path file(Path dir, long from, long to) {
    return dir.resolve(String.format(Locale.ROOT, "%012d-%012d.slice.gz", from, to));
  }

  /** Downloads what is missing of tiles {@code from} (inclusive) to {@code to} (exclusive). */
  public Result fetch(Path dir, long from, long to) throws IOException {
    Files.createDirectories(dir);
    int files = files(dir, from, to).size();
    List<SliceFile.Totals> written =
        inChunks(
            log.name(),
            threads,
            from,
            to,
            (first, end) -> !Files.exists(file(dir, first, end)),
            (first, end) -> chunk(dir, first, end));
    return new Result(
        files,
        files - written.size(),
        written.stream().mapToLong(SliceFile.Totals::entries).sum(),
        written.stream().mapToLong(SliceFile.Totals::rejected).sum());
  }

  /** Whether tiles {@code from} (inclusive) to {@code to} (exclusive) still have to be fetched. */
  @FunctionalInterface
  public interface Missing {
    boolean test(long from, long to);
  }

  /** Downloads tiles {@code from} (inclusive) to {@code to} (exclusive), one after the other. */
  @FunctionalInterface
  public interface Chunk<T> {
    T download(long from, long to) throws IOException;
  }

  /**
   * Downloads a range in chunks of at most {@value #CHUNK_TILES} tiles, {@code threads} at the same
   * time. The first failure stops all of them.
   *
   * @return the results of the chunks that were missing, in no order
   */
  public static <T> List<T> inChunks(
      String log, int threads, long from, long to, Missing missing, Chunk<T> chunk) {
    List<T> results = new ArrayList<>();
    ExecutorService pool =
        Executors.newFixedThreadPool(threads, Thread.ofPlatform().name("fc-slice-", 0).factory());
    try {
      ExecutorCompletionService<T> done = new ExecutorCompletionService<>(pool);
      int chunks = 0;
      int todo = 0;
      for (long t = from; t < to; t += CHUNK_TILES) {
        long first = t;
        long end = Math.min(to, t + CHUNK_TILES);
        chunks++;
        if (missing.test(first, end)) {
          done.submit(() -> chunk.download(first, end));
          todo++;
        }
      }
      LOG.info("slice of {}: {} parts, {} to download", log, chunks, todo);
      for (int i = 1; i <= todo; i++) {
        results.add(done.take().get());
        LOG.info("slice of {}: {} of {} parts downloaded", log, i, todo);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    } catch (ExecutionException e) {
      throw new IllegalStateException("download of " + log + " stopped", e.getCause());
    } finally {
      // Waits for the workers, so that none still writes when the caller tries again.
      pool.shutdownNow();
      pool.close();
    }
    return results;
  }

  private SliceFile.Totals chunk(Path dir, long from, long to) throws IOException {
    Path file = file(dir, from, to);
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    List<Long> tiles = new ArrayList<>();
    for (long t = from; t < to; t++) {
      tiles.add(t);
    }
    SliceFile.Totals totals = write(tmp, tiles);
    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    return totals;
  }

  /** Fetches the tiles one after the other into one file. */
  private SliceFile.Totals write(Path file, List<Long> tiles) throws IOException {
    long entries = 0;
    long rejected = 0;
    try (SliceFile.Writer w =
        new SliceFile.Writer(
            Files.newOutputStream(file), log.name(), tiles.getFirst(), tiles.size())) {
      for (long tile : tiles) {
        if (Thread.currentThread().isInterrupted()) {
          throw new InterruptedIOException("stopped before tile " + tile);
        }
        List<SliceEntry> read = entries(tile);
        for (SliceEntry e : read) {
          w.write(e);
        }
        entries += read.size();
        rejected += TileClient.FULL_WIDTH - read.size();
      }
      w.finish(rejected);
    }
    return new SliceFile.Totals(entries, rejected);
  }

  /** The readable entries of a tile; a tile over the size cap has none. */
  private List<SliceEntry> entries(long tile) {
    DecodedTile decoded;
    try {
      decoded = source.fetch(log, tile, TileClient.FULL_WIDTH);
    } catch (CtFetchException e) {
      if (e.reason() != Reason.TOO_LARGE) {
        throw e;
      }
      LOG.warn("tile {} of {} left out: {}", tile, log.name(), e.getMessage());
      return List.of();
    }
    for (LeafDecoder.Rejected r : decoded.rejected()) {
      LOG.warn("tile {} of {}: rejected {}", tile, log.name(), r);
    }
    List<SliceEntry> entries = new ArrayList<>(decoded.entries().size());
    for (LogEntry e : decoded.entries()) {
      try {
        CertNames names = CertNames.extract(e);
        List<String> all = new ArrayList<>(names.dnsNames());
        names.commonName().ifPresent(all::add);
        entries.add(new SliceEntry(e.index(), e.timestampMillis(), e.leafHash(), all));
      } catch (MalformedEntryException ex) {
        LOG.warn("entry {} of {} rejected: {}", e.index(), log.name(), ex.getMessage());
      }
    }
    return entries;
  }

  /**
   * What a sample of tiles costs.
   *
   * @param tiles tiles fetched
   * @param entries readable entries
   * @param fileBytes size of the sample as a slice file
   * @param fetchMillis fetch times of all tiles added up
   * @param wallMillis from the first request to the last answer
   */
  public record Sample(
      int tiles, long entries, long fileBytes, long fetchMillis, long wallMillis) {}

  /** The entries of one tile and how long it took to fetch and decode them. */
  private record Timed(List<SliceEntry> entries, long millis) {}

  /** Fetches single tiles, {@code threads} at a time, and keeps nothing. */
  public Sample measure(List<Long> tiles) throws IOException {
    long start = System.nanoTime();
    List<Timed> fetched = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      List<Future<Timed>> runs = new ArrayList<>();
      for (long tile : tiles) {
        runs.add(
            pool.submit(() -> {
              long began = System.nanoTime();
              List<SliceEntry> entries = entries(tile);
              return new Timed(entries, millisSince(began));
            }));
      }
      for (Future<Timed> run : runs) {
        fetched.add(run.get());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    } catch (ExecutionException e) {
      throw new IllegalStateException("sample of " + log.name() + " failed", e.getCause());
    }
    long wall = millisSince(start);
    long entries = 0;
    long millis = 0;
    Path file = Files.createTempFile("firstcert-sample", ".slice.gz");
    try {
      try (SliceFile.Writer w =
          new SliceFile.Writer(
              Files.newOutputStream(file), log.name(), tiles.getFirst(), tiles.size())) {
        for (Timed t : fetched) {
          for (SliceEntry e : t.entries()) {
            w.write(e);
          }
          entries += t.entries().size();
          millis += t.millis();
        }
        w.finish((long) tiles.size() * TileClient.FULL_WIDTH - entries);
      }
      return new Sample(tiles.size(), entries, Files.size(file), millis, wall);
    } finally {
      Files.delete(file);
    }
  }

  private static long millisSince(long nanos) {
    return (System.nanoTime() - nanos) / 1_000_000;
  }
}
