package firstcert.app.eval;

import firstcert.app.eval.Tuner.Slice;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.core.watchlist.TrancoList;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * The listed domains with a certificate in the dev slice, as amendment 2 defines them. Used only to
 * choose the rank weight.
 *
 * <p>Most feeds are restricted: only {@link Counts} may be printed or written, never a domain.
 */
public final class Positives {
  static final Instant FROM = Instant.parse("2026-12-10T00:00:00Z");
  static final Instant TO = Instant.parse("2026-12-28T00:00:00Z");

  /** A listing source with its folders in the feed store. */
  public enum Feed {
    PHISHSTATS,
    PHISHUNT,
    PHISHTANK,
    OPENPHISH,
    CERTPL;

    private boolean inPublicStore() {
      return this == PHISHUNT || this == CERTPL;
    }

    private List<String> folders() {
      String folder = name().toLowerCase(Locale.ROOT);
      return this == PHISHSTATS ? List.of(folder, folder + "_titles") : List.of(folder);
    }
  }

  /**
   * Totals.
   *
   * @param listedByFeed the kept positives that each feed lists; a domain can be in several
   */
  public record Counts(
      int withCertificate,
      int listedBeforeCertificate,
      int dateUnknown,
      int kept,
      int keptOutsideCertPolska,
      Map<Feed, Integer> listedByFeed) {}

  private static final class Listing {
    final Map<Feed, Long> firstSeen = new EnumMap<>(Feed.class);
    boolean dateKnown;
    long certificate = Long.MAX_VALUE;

    long earliest() {
      return Collections.min(firstSeen.values());
    }

    synchronized void addCertificate(long time) {
      certificate = Math.min(certificate, time);
    }
  }

  private final Set<String> domains = new HashSet<>();
  private final Set<String> outsideCertPolska = new HashSet<>();
  private final Counts counts;

  private Positives(Collection<Map.Entry<String, Listing>> withCertificate) {
    int early = 0;
    int unknown = 0;
    Map<Feed, Integer> byFeed = new TreeMap<>();
    for (Map.Entry<String, Listing> e : withCertificate) {
      Listing l = e.getValue();
      if (!l.dateKnown) {
        unknown++;
      } else if (l.earliest() < l.certificate) {
        early++;
      } else {
        domains.add(e.getKey());
        if (!l.firstSeen.keySet().equals(Set.of(Feed.CERTPL))) {
          outsideCertPolska.add(e.getKey());
        }
        l.firstSeen.keySet().forEach(f -> byFeed.merge(f, 1, Integer::sum));
      }
    }
    this.counts =
        new Counts(
            withCertificate.size(),
            early,
            unknown,
            domains.size(),
            outsideCertPolska.size(),
            byFeed);
  }

  public Counts counts() {
    return counts;
  }

  /** How many of these domains are positives. */
  public VariantChoice.Hits among(Collection<String> found) {
    return new VariantChoice.Hits(
        (int) found.stream().distinct().filter(domains::contains).count(),
        (int) found.stream().distinct().filter(outsideCertPolska::contains).count());
  }

  /**
   * Reads the feeds and looks for their domains in the slice.
   *
   * @param publicStore a checkout of the {@code data} branch
   * @param privateStore a checkout of firstcert-feeds
   * @param tranco domains on it are left out
   */
  public static Positives find(
      Path publicStore, Path privateStore, TrancoList tranco, List<Slice> slices, int threads)
      throws IOException {
    Map<String, Listing> listings = new HashMap<>();
    Normalizer normalizer = new Normalizer();
    for (Feed feed : Feed.values()) {
      Path data = (feed.inPublicStore() ? publicStore : privateStore).resolve("data");
      Set<String> firstPolls = firstPolls(data.resolve("polls.csv"));
      for (String folder : feed.folders()) {
        read(data.resolve(folder), feed, firstPolls, normalizer, listings);
      }
    }
    listings
        .values()
        .removeIf(l -> l.earliest() < FROM.toEpochMilli() || l.earliest() >= TO.toEpochMilli());
    tranco.forEachRegistrable((domain, rank) -> listings.remove(domain));
    findCertificates(new ConcurrentHashMap<>(listings), normalizer, slices, threads);
    return new Positives(
        listings.entrySet().stream()
            .filter(e -> e.getValue().certificate != Long.MAX_VALUE)
            .toList());
  }

  /** The times of OpenPhish's polls whose entries were listed at an unknown earlier time. */
  private static Set<String> firstPolls(Path polls) throws IOException {
    Set<String> times = new HashSet<>();
    for (Map<String, String> row : rows(polls, 7)) {
      if (field(row, "source").equals("openphish") && field(row, "backfill").equals("true")) {
        times.add(field(row, "polled_at"));
      }
    }
    return times;
  }

  private static void read(
      Path folder,
      Feed feed,
      Set<String> firstPolls,
      Normalizer normalizer,
      Map<String, Listing> listings)
      throws IOException {
    List<Path> files;
    try (Stream<Path> found = Files.walk(folder)) {
      files = found.filter(p -> p.toString().endsWith(".csv")).sorted().toList();
    }
    for (Path file : files) {
      for (Map<String, String> row : rows(file, 6)) {
        // A title can hold commas, but it comes after the columns that are read here.
        if (row.getOrDefault("ct_only", "").equals("true")
            || !(normalizer.normalize(field(row, "host"))
                instanceof Normalized(NormalizedName n))) {
          continue;
        }
        String time = field(row, feed == Feed.OPENPHISH ? "polled_at" : "first_seen");
        if (time.isEmpty()) {
          continue;
        }
        Listing l = listings.computeIfAbsent(n.registrable(), d -> new Listing());
        l.firstSeen.merge(feed, Instant.parse(time).toEpochMilli(), Math::min);
        l.dateKnown |= feed != Feed.OPENPHISH || !firstPolls.contains(time);
      }
    }
  }

  /**
   * The rows of a CSV file by column name.
   *
   * @param columns only the first ones are split; no field in them can hold a comma or a quote
   */
  private static List<Map<String, String>> rows(Path file, int columns) throws IOException {
    List<String> lines = Files.readAllLines(file);
    List<String> header = List.of(lines.getFirst().split(",", -1));
    List<Map<String, String>> rows = new ArrayList<>();
    for (String line : lines.subList(1, lines.size())) {
      List<String> fields = List.of(line.split(",", columns + 1));
      Map<String, String> row = new HashMap<>();
      for (int i = 0; i < Math.min(Math.min(columns, header.size()), fields.size()); i++) {
        row.put(header.get(i), fields.get(i));
      }
      rows.add(row);
    }
    return rows;
  }

  private static String field(Map<String, String> row, String column) {
    String value = row.get(column);
    if (value == null) {
      // Without the row: it can hold a restricted host.
      throw new IllegalArgumentException("a row without the column " + column);
    }
    return value;
  }

  private static void findCertificates(
      Map<String, Listing> listings, Normalizer normalizer, List<Slice> slices, int threads)
      throws IOException {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> files = new ArrayList<>();
      for (Slice slice : slices) {
        for (Path file : slice.files()) {
          files.add(
              pool.submit(() -> {
                SliceFile.read(
                    file,
                    slice.log(),
                    e -> {
                      if (e.timeMillis() < slice.fromMillis()
                          || e.timeMillis() >= slice.toMillis()) {
                        return;
                      }
                      for (String s : e.names()) {
                        if (normalizer.normalize(s) instanceof Normalized(NormalizedName n)) {
                          Listing l = listings.get(n.registrable());
                          if (l != null) {
                            l.addCertificate(e.timeMillis());
                          }
                        }
                      }
                    });
                return null;
              }));
        }
      }
      for (Future<?> f : files) {
        f.get();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    } catch (ExecutionException e) {
      throw new IOException("cannot read the slice", e.getCause());
    } finally {
      pool.shutdownNow();
      pool.close();
    }
  }
}
