package firstcert.app.eval;

import firstcert.core.match.BrandIndex;
import firstcert.core.match.Match;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.score.FeatureExtractor;
import firstcert.core.score.MatchClass;
import firstcert.core.score.MatchFeatures;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * The matches of names as fixed-size records for {@code scripts/train_scorer.py}, which holds the
 * same layout: domain hash (8 bytes), brand id (4), suffix number (4), then one byte each for
 * class, place, keyword, digits, hyphens, length, suppressed as a whole word, and listed; little
 * endian. Matches that are ignored in any case are left out. A restricted feed's domains are in the
 * file with the listed names only as hashes, but it is private like the feed.
 */
public final class FeatureFile {
  static final int RECORD_BYTES = 24;

  /** The features that make two matches of a domain the same example. */
  private record Row(String domain, MatchFeatures features) {}

  private FeatureFile() {}

  /**
   * Writes {@code out} and, next to it, {@code <out>.suffixes} with one suffix a line, in the order
   * of their numbers.
   *
   * @param sliceNames as {@link SliceNames} writes them
   * @param listed domains of the slice that are left out, one a line
   * @param positives registrable domain and host
   * @return the number of records
   */
  public static long write(
      BrandIndex index,
      FeatureExtractor extractor,
      Path sliceNames,
      Path listed,
      Path positives,
      int threads,
      Path out)
      throws IOException {
    Map<String, Integer> suffixes = new ConcurrentHashMap<>();
    AtomicInteger nextSuffix = new AtomicInteger();
    LongAdder records = new LongAdder();
    Set<String> listedDomains = new HashSet<>(Files.readAllLines(listed));
    Normalizer normalizer = new Normalizer();
    try (OutputStream file = Files.newOutputStream(out)) {
      for (boolean positive : new boolean[] {true, false}) {
        Parallel.lines(
            positive ? positives : sliceNames,
            threads,
            lines -> {
              Set<Row> rows = new LinkedHashSet<>();
              for (String line : lines) {
                String name = line.substring(line.indexOf('\t') + 1);
                if (!(normalizer.normalize(name) instanceof Normalized(NormalizedName n))
                    || (!positive && listedDomains.contains(n.registrable()))) {
                  continue;
                }
                List<Match> matches = index.match(n);
                for (MatchFeatures f : extractor.of(n, matches)) {
                  // Only whole words can be freed from rule 1 by the training script.
                  if (f != null && (!f.suppressed() || f.matchClass() == MatchClass.EXACT_WORD)) {
                    rows.add(new Row(n.registrable(), f));
                  }
                }
              }
              ByteBuffer buffer =
                  ByteBuffer.allocate(rows.size() * RECORD_BYTES).order(ByteOrder.LITTLE_ENDIAN);
              for (Row row : rows) {
                MatchFeatures f = row.features();
                buffer
                    .putLong(domainHash(row.domain()))
                    .putInt(f.brandId())
                    .putInt(suffixes.computeIfAbsent(f.suffix(), s -> nextSuffix.getAndIncrement()))
                    .put(code(f.matchClass()))
                    .put(code(f.place()))
                    .put((byte) (f.keyword() ? 1 : 0))
                    .put((byte) f.digits())
                    .put((byte) f.hyphens())
                    .put((byte) f.length())
                    .put((byte) (f.suppressed() ? 1 : 0))
                    .put((byte) (positive ? 1 : 0));
              }
              records.add(rows.size());
              synchronized (file) {
                file.write(buffer.array());
              }
            });
      }
    }
    List<String> names = new ArrayList<>(suffixes.keySet());
    suffixes.forEach((suffix, number) -> names.set(number, suffix));
    Files.write(out.resolveSibling(out.getFileName() + ".suffixes"), names);
    return records.sum();
  }

  private static byte code(MatchClass c) {
    return switch (c) {
      case EXACT_WORD -> 0;
      case EXACT_INSIDE -> 1;
      case TYPO -> 2;
      case APPROX -> 3;
    };
  }

  private static byte code(MatchFeatures.Place p) {
    return switch (p) {
      case WHOLE -> 0;
      case PART -> 1;
      case SUBDOMAIN -> 2;
    };
  }

  /** The first 8 bytes of the domain's SHA-256; also decides its part in cross-validation. */
  static long domainHash(String domain) {
    try {
      return ByteBuffer.wrap(
              MessageDigest.getInstance("SHA-256")
                  .digest(domain.getBytes(StandardCharsets.US_ASCII)))
          .getLong();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
