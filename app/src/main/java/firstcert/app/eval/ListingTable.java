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
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Every listing of the five feeds in one table, for {@code scripts/scorer_v3.py} (amendment 4).
 * OpenPhish comes from the commits of its public repository, not from our polls. Most feeds are
 * restricted: the table is private, only the counts may be shown.
 */
public final class ListingTable {
  private ListingTable() {}

  /**
   * Writes one line for each host and feed, sorted: registrable domain, host, feed, time in ms,
   * earliest possible time in ms, and as 1 or 0 whether the domain is on the Tranco list and
   * whether it is on shared hosting. phishunt rows with ct_only are left out.
   *
   * @param publicStore a checkout of the {@code data} branch
   * @param privateStore a checkout of firstcert-feeds
   * @param openPhish what {@code scripts/openphish_history.py} writes
   * @return the number of hosts by feed
   */
  public static Map<Feed, Integer> write(
      Path publicStore, Path privateStore, Path openPhish, TrancoList tranco, Path out)
      throws IOException {
    record Key(String domain, String host, Feed feed) {}
    record Times(long time, long worst) {
      Times earlier(Times other) {
        return new Times(Math.min(time, other.time), Math.min(worst, other.worst));
      }
    }
    Map<Key, Times> table = new HashMap<>();
    Normalizer normalizer = new Normalizer();
    for (Feed feed : Feed.values()) {
      if (feed == Feed.OPENPHISH) {
        continue;
      }
      Path data = (feed.inPublicStore() ? publicStore : privateStore).resolve("data");
      for (String folder : feed.folders()) {
        List<Path> files;
        try (Stream<Path> found = Files.walk(data.resolve(folder))) {
          files = found.filter(p -> p.toString().endsWith(".csv")).sorted().toList();
        }
        for (Path file : files) {
          for (Map<String, String> row : Positives.rows(file, 6)) {
            String time = Positives.field(row, "first_seen");
            if (!row.getOrDefault("ct_only", "").equals("true")
                && !time.isEmpty()
                && normalizer.normalize(Positives.field(row, "host"))
                    instanceof Normalized(NormalizedName n)) {
              long millis = Instant.parse(time).toEpochMilli();
              table.merge(
                  new Key(n.registrable(), n.ascii(), feed),
                  new Times(millis, millis),
                  Times::earlier);
            }
          }
        }
      }
    }
    for (String line : Files.readAllLines(openPhish)) {
      String[] f = line.split("\t", -1);
      if (normalizer.normalize(f[0]) instanceof Normalized(NormalizedName n)) {
        long millis = Instant.parse(f[1]).toEpochMilli();
        // Without a commit before it, the host may have been listed at any earlier time.
        long worst = f[2].isEmpty() ? 0 : Instant.parse(f[2]).toEpochMilli();
        table.merge(
            new Key(n.registrable(), n.ascii(), Feed.OPENPHISH),
            new Times(millis, worst),
            Times::earlier);
      }
    }

    Set<String> popular = new HashSet<>();
    tranco.forEachRegistrable((domain, rank) -> popular.add(domain));
    Map<Feed, Integer> hosts = new EnumMap<>(Feed.class);
    List<String> lines = new ArrayList<>(table.size());
    table.forEach((k, t) -> {
      hosts.merge(k.feed(), 1, Integer::sum);
      lines.add(
          String.join(
              "\t",
              k.domain(),
              k.host(),
              k.feed().name(),
              Long.toString(t.time()),
              Long.toString(t.worst()),
              popular.contains(k.domain()) ? "1" : "0",
              Normalizer.isPrivateSuffix(k.domain()) ? "1" : "0"));
    });
    lines.sort(null);
    Files.write(out, lines);
    return hosts;
  }
}
