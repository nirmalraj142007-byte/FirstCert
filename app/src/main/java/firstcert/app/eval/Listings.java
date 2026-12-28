package firstcert.app.eval;

import firstcert.app.eval.Positives.Feed;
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
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The listed domains of amendment 3: those to train scorer v2 with and those to test with.
 *
 * <p>Most feeds are restricted: the files written here are private, only {@link Counts} may be
 * shown.
 */
public final class Listings {
  static final Instant TRAIN_FROM = Instant.parse("2026-01-01T00:00:00Z");
  static final Instant TEST_FROM = Instant.parse("2026-12-10T00:00:00Z");
  static final Instant TEST_TO = Instant.parse("2026-12-28T00:00:00Z");
  private static final Set<Feed> TRAIN_FEEDS = EnumSet.of(Feed.PHISHUNT, Feed.PHISHTANK);
  private static final Set<Feed> MAIN_GROUP = EnumSet.complementOf(EnumSet.of(Feed.CERTPL));

  /**
   * Totals.
   *
   * @param listed domains that any feed lists at any time
   * @param trainByFeed the training domains that each feed lists; a domain can be in both
   * @param unknownDate main-group domains known only from the first OpenPhish poll, left out
   */
  public record Counts(
      int listed,
      int train,
      Map<Feed, Integer> trainByFeed,
      int test,
      Map<Feed, Integer> testByFeed,
      int testOnSharedHosting,
      int unknownDate) {}

  /** One host in one feed. */
  private record Listing(Feed feed, String host, long time, boolean dateKnown) {}

  private Listings() {}

  /**
   * Reads the feeds and writes {@code listed.txt} (domain), {@code train.tsv} (domain, host) and
   * {@code test.tsv} (domain, host) and {@code test_domains.tsv} (domain, feeds, whether it is on
   * shared hosting).
   *
   * @param publicStore a checkout of the {@code data} branch
   * @param privateStore a checkout of firstcert-feeds
   * @param tranco domains on it are neither in training nor in the test
   */
  public static Counts write(Path publicStore, Path privateStore, TrancoList tranco, Path out)
      throws IOException {
    Map<String, List<Listing>> byDomain = read(publicStore, privateStore);
    Files.write(out.resolve("listed.txt"), byDomain.keySet());
    int listed = byDomain.size();
    tranco.forEachRegistrable((domain, rank) -> byDomain.remove(domain));

    Map<Feed, Integer> trainByFeed = new EnumMap<>(Feed.class);
    Map<Feed, Integer> testByFeed = new EnumMap<>(Feed.class);
    List<String> train = new ArrayList<>();
    List<String> test = new ArrayList<>();
    List<String> testDomains = new ArrayList<>();
    int trainCount = 0;
    int shared = 0;
    int unknown = 0;
    for (Map.Entry<String, List<Listing>> e : byDomain.entrySet()) {
      String domain = e.getKey();
      List<Listing> all = e.getValue();
      long earliest = all.stream().mapToLong(Listing::time).min().orElseThrow();
      List<Listing> forTraining =
          all.stream()
              .filter(
                  l -> TRAIN_FEEDS.contains(l.feed()) && isBetween(l.time(), TRAIN_FROM, TEST_FROM))
              .toList();
      List<Listing> forTest = all.stream().filter(l -> MAIN_GROUP.contains(l.feed())).toList();
      if (isBetween(earliest, TRAIN_FROM, TEST_FROM) && !forTraining.isEmpty()) {
        trainCount++;
        add(domain, forTraining, train, trainByFeed);
      } else if (isBetween(earliest, TEST_FROM, TEST_TO) && !forTest.isEmpty()) {
        if (all.stream().noneMatch(Listing::dateKnown)) {
          unknown++;
          continue;
        }
        add(domain, forTest, test, testByFeed);
        boolean onSharedHosting = Normalizer.isPrivateSuffix(domain);
        shared += onSharedHosting ? 1 : 0;
        testDomains.add(domain + "\t" + feeds(forTest) + "\t" + onSharedHosting);
      }
    }
    Files.write(out.resolve("train.tsv"), train);
    Files.write(out.resolve("test.tsv"), test);
    Files.write(out.resolve("test_domains.tsv"), testDomains);
    return new Counts(
        listed, trainCount, trainByFeed, testDomains.size(), testByFeed, shared, unknown);
  }

  private static boolean isBetween(long time, Instant from, Instant to) {
    return time >= from.toEpochMilli() && time < to.toEpochMilli();
  }

  private static void add(
      String domain, Collection<Listing> listings, List<String> lines, Map<Feed, Integer> byFeed) {
    listings.stream().map(Listing::host).distinct().forEach(h -> lines.add(domain + "\t" + h));
    listings.stream().map(Listing::feed).distinct().forEach(f -> byFeed.merge(f, 1, Integer::sum));
  }

  private static String feeds(Collection<Listing> listings) {
    return listings.stream()
        .map(l -> l.feed().name())
        .collect(Collectors.toCollection(TreeSet::new))
        .stream()
        .collect(Collectors.joining(","));
  }

  /** The listings of every domain, without phishunt rows with ct_only. */
  private static Map<String, List<Listing>> read(Path publicStore, Path privateStore)
      throws IOException {
    Map<String, List<Listing>> byDomain = new TreeMap<>();
    Normalizer normalizer = new Normalizer();
    for (Feed feed : Feed.values()) {
      Path data = (feed.inPublicStore() ? publicStore : privateStore).resolve("data");
      Set<String> firstPolls = Positives.firstPolls(data.resolve("polls.csv"));
      for (String folder : feed.folders()) {
        List<Path> files;
        try (Stream<Path> found = Files.walk(data.resolve(folder))) {
          files = found.filter(p -> p.toString().endsWith(".csv")).sorted().toList();
        }
        for (Path file : files) {
          for (Map<String, String> row : Positives.rows(file, 6)) {
            String time = Positives.field(row, feed == Feed.OPENPHISH ? "polled_at" : "first_seen");
            if (row.getOrDefault("ct_only", "").equals("true")
                || time.isEmpty()
                || !(normalizer.normalize(Positives.field(row, "host"))
                    instanceof Normalized(NormalizedName n))) {
              continue;
            }
            byDomain
                .computeIfAbsent(n.registrable(), d -> new ArrayList<>())
                .add(
                    new Listing(
                        feed,
                        n.ascii(),
                        Instant.parse(time).toEpochMilli(),
                        feed != Feed.OPENPHISH || !firstPolls.contains(time)));
          }
        }
      }
    }
    return byDomain;
  }
}
