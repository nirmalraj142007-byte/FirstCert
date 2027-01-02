package firstcert.app.detect;

import com.google.common.hash.HashFunction;
import com.google.common.hash.Hashing;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.function.ObjIntConsumer;
import java.util.zip.GZIPInputStream;

/**
 * The names of {@code baselines/dnstwist}, each as a 64-bit hash with the rank of its brand: 12
 * bytes for a name. With 5 million names a wrong hit among 10 million domains a day has a
 * probability of about 1 in 400,000. Thread-safe.
 */
public final class PermutationSet {
  private static final HashFunction HASH = Hashing.sipHash24();

  /** Sorted. */
  private final long[] hashes;

  /** The rank of the brand of the name with the hash at the same place. */
  private final int[] ranks;

  private PermutationSet(long[] hashes, int[] ranks) {
    this.hashes = hashes;
    this.ranks = ranks;
  }

  /**
   * Reads the file three times, so that the names are never in memory.
   *
   * @param file gzip; registrable domain, tab and rank on every line, lines with # are the header
   */
  public static PermutationSet read(Path file) {
    int[] count = new int[1];
    forEach(file, (name, rank) -> count[0]++);
    long[] hashes = new long[count[0]];
    count[0] = 0;
    forEach(file, (name, rank) -> hashes[count[0]++] = hash(name));
    Arrays.sort(hashes);
    int[] ranks = new int[hashes.length];
    forEach(file, (name, rank) -> ranks[Arrays.binarySearch(hashes, hash(name))] = rank);
    return new PermutationSet(hashes, ranks);
  }

  private static void forEach(Path file, ObjIntConsumer<String> each) {
    try (BufferedReader in =
        new BufferedReader(
            new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(file), 1 << 16),
                StandardCharsets.US_ASCII))) {
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        if (line.startsWith("#")) {
          continue;
        }
        int tab = line.indexOf('\t');
        int rank = tab < 1 ? 0 : Integer.parseInt(line.substring(tab + 1));
        if (rank < 1) {
          throw new IOException("bad line: " + line);
        }
        each.accept(line.substring(0, tab), rank);
      }
    } catch (IOException | NumberFormatException e) {
      throw new UncheckedIOException(
          "cannot read " + file, e instanceof IOException io ? io : new IOException(e));
    }
  }

  private static long hash(String name) {
    return HASH.hashString(name, StandardCharsets.US_ASCII).asLong();
  }

  /** The rank of the best known brand that the domain is made from, or 0. */
  int rank(String registrable) {
    int at = Arrays.binarySearch(hashes, hash(registrable));
    return at < 0 ? 0 : ranks[at];
  }

  /** The number of names. */
  public int size() {
    return hashes.length;
  }
}
