package firstcert.app.eval;

import firstcert.core.match.BrandIndex;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.PieceFeatures;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The hashed features of names for {@code scripts/scorer_v3.py}, little endian and in the order of
 * the names: {@code <out>.counts} has the number of features of every line (4 bytes), {@code out}
 * the features one line after the other (4 bytes each). The files are private like the names.
 */
public final class PieceFile {
  private static final int CHUNK = 5_000;

  private record Chunk(ByteBuffer counts, ByteBuffer features, long names) {}

  private PieceFile() {}

  /**
   * Writes both files.
   *
   * @param names registrable domain, tab, name; the lines of a domain are next to each other. A
   *     name with the same features as an earlier one of its domain, and one that cannot be
   *     normalized, get the count 0.
   * @return the number of names with features
   */
  public static long write(
      BrandIndex index, PieceFeatures features, Path names, int threads, Path out)
      throws IOException {
    Path countsFile = out.resolveSibling(out.getFileName() + ".counts");
    Normalizer normalizer = new Normalizer();
    Queue<Future<Chunk>> running = new ArrayDeque<>();
    long total = 0;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try (BufferedReader in = Files.newBufferedReader(names);
        OutputStream counts = Files.newOutputStream(countsFile);
        OutputStream values = Files.newOutputStream(out)) {
      List<String> lines = new ArrayList<>();
      String domain = "";
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        String next = line.substring(0, line.indexOf('\t'));
        if (lines.size() >= CHUNK && !next.equals(domain)) {
          List<String> full = lines;
          running.add(pool.submit(() -> chunk(index, features, normalizer, full)));
          lines = new ArrayList<>();
          if (running.size() > 4 * threads) {
            total += write(running.remove().get(), counts, values);
          }
        }
        domain = next;
        lines.add(line);
      }
      List<String> rest = lines;
      running.add(pool.submit(() -> chunk(index, features, normalizer, rest)));
      while (!running.isEmpty()) {
        total += write(running.remove().get(), counts, values);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    } catch (ExecutionException e) {
      throw new IOException("cannot work on " + names, e.getCause());
    } finally {
      pool.shutdownNow();
      pool.close();
    }
    return total;
  }

  private static long write(Chunk chunk, OutputStream counts, OutputStream values)
      throws IOException {
    counts.write(chunk.counts().array());
    values.write(chunk.features().array());
    return chunk.names();
  }

  private static Chunk chunk(
      BrandIndex index, PieceFeatures features, Normalizer normalizer, List<String> lines) {
    List<int[]> rows = new ArrayList<>(lines.size());
    Set<IntBuffer> seen = new HashSet<>();
    String domain = "";
    int size = 0;
    long names = 0;
    for (String line : lines) {
      int tab = line.indexOf('\t');
      if (!domain.contentEquals(line.subSequence(0, tab))) {
        domain = line.substring(0, tab);
        seen.clear();
      }
      int[] row = {};
      if (normalizer.normalize(line.substring(tab + 1)) instanceof Normalized(NormalizedName n)) {
        int[] all = features.of(n, index.match(n)).features();
        if (seen.add(IntBuffer.wrap(all))) {
          row = all;
          names++;
        }
      }
      rows.add(row);
      size += row.length;
    }
    ByteBuffer counts = buffer(rows.size());
    ByteBuffer values = buffer(size);
    for (int[] row : rows) {
      counts.putInt(row.length);
      for (int v : row) {
        values.putInt(v);
      }
    }
    return new Chunk(counts, values, names);
  }

  private static ByteBuffer buffer(int integers) {
    return ByteBuffer.allocate(Integer.BYTES * integers).order(ByteOrder.LITTLE_ENDIAN);
  }
}
