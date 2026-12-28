package firstcert.app.eval;

import firstcert.app.eval.Tuner.Slice;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Writes every different name of a slice once: registrable domain, tab, name in lowercase punycode
 * without a wildcard label. All detectors of the test of amendment 3 read this file.
 */
public final class SliceNames {

  /**
   * Totals.
   *
   * @param entries log entries inside the time range
   * @param names different names
   */
  public record Counts(long entries, long names) {}

  private SliceNames() {}

  /**
   * Writes the file, with the names in no order.
   *
   * @param capacity places in the set of names, a power of two; three quarters can be used
   */
  public static Counts write(List<Slice> slices, int threads, int capacity, Path out)
      throws IOException {
    Seen seen = new Seen(capacity);
    LongAdder entries = new LongAdder();
    LongAdder names = new LongAdder();
    Normalizer normalizer = new Normalizer();
    try (BufferedWriter w = Files.newBufferedWriter(out)) {
      List<Callable<Void>> tasks = new ArrayList<>();
      for (Slice slice : slices) {
        for (Path file : slice.files()) {
          tasks.add(() -> {
            StringBuilder lines = new StringBuilder();
            SliceFile.read(
                file,
                slice.log(),
                e -> {
                  if (e.timeMillis() < slice.fromMillis() || e.timeMillis() >= slice.toMillis()) {
                    return;
                  }
                  entries.increment();
                  for (String s : e.names()) {
                    if (normalizer.normalize(s) instanceof Normalized(NormalizedName n)
                        && seen.add(n.ascii())) {
                      names.increment();
                      lines.append(n.registrable()).append('\t').append(n.ascii()).append('\n');
                    }
                  }
                });
            synchronized (w) {
              w.append(lines);
            }
            return null;
          });
        }
      }
      Parallel.run(tasks, threads);
    }
    return new Counts(entries.sum(), names.sum());
  }

  /**
   * A set of 64-bit hashes of names, for many threads. Among 20 million names two get the same hash
   * with a probability of about 1 in 100,000.
   */
  static final class Seen {
    private final AtomicLongArray table;
    private final LongAdder size = new LongAdder();

    /**
     * @param capacity a power of two
     */
    Seen(int capacity) {
      table = new AtomicLongArray(capacity);
    }

    boolean add(String name) {
      long hash = hash(name);
      int mask = table.length() - 1;
      for (int i = (int) (hash >>> 32) & mask; ; i = (i + 1) & mask) {
        long there = table.get(i);
        if (there == 0) {
          there = table.compareAndExchange(i, 0, hash);
          if (there == 0) {
            size.increment();
            if (size.intValue() > table.length() / 4 * 3) {
              throw new IllegalStateException("more names than expected");
            }
            return true;
          }
        }
        if (there == hash) {
          return false;
        }
      }
    }

    /** FNV-1a with a final mix, never 0. */
    private static long hash(String s) {
      long h = 0xcbf29ce484222325L;
      for (int i = 0; i < s.length(); i++) {
        h = (h ^ s.charAt(i)) * 0x100000001b3L;
      }
      h = (h ^ (h >>> 32)) * 0xd6e8feb86659fd93L;
      h = (h ^ (h >>> 32)) * 0xd6e8feb86659fd93L;
      h ^= h >>> 32;
      return h == 0 ? 1 : h;
    }
  }
}
