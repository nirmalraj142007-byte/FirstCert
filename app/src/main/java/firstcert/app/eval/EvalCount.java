package firstcert.app.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.app.eval.Positives.Feed;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * How many registrable domains meet rules 1 and 2 of docs/eval_rules.md so far: first listed since
 * the window opened, and not on the Tranco list. Most feeds are restricted, so these are totals
 * only. Rules 3 and 4 need the certificates and are not applied.
 *
 * @param since the start of the window
 * @param until the last time the feeds were read, from which the days are counted
 * @param byFeed the domains that each feed lists; a domain can be in several
 * @param main listed by any feed but CERT Polska
 * @param certPolskaOnly listed by CERT Polska alone
 */
public record EvalCount(
    Instant since, Instant until, Map<Feed, Total> byFeed, Total main, Total certPolskaOnly) {

  /**
   * Distinct registrable domains.
   *
   * @param hosting those whose public suffix is a private one, such as vercel.app
   */
  public record Total(int own, int hosting) {
    Total plus(boolean isHosting) {
      return isHosting ? new Total(own, hosting + 1) : new Total(own + 1, hosting);
    }

    public int all() {
      return own + hosting;
    }
  }

  private static final Total NONE = new Total(0, 0);

  /** What is known of a domain. */
  private static final class Listed {
    final Set<Feed> feeds = EnumSet.noneOf(Feed.class);
    long earliest = Long.MAX_VALUE;
    boolean popular;
    boolean hosting;
  }

  /**
   * Counts.
   *
   * @param table what {@link ListingTable} writes
   */
  public static EvalCount of(Path table, Instant since, Instant until) throws IOException {
    if (!since.isBefore(until)) {
      throw new IllegalArgumentException("nothing was read since " + since);
    }
    Map<String, Listed> domains = new HashMap<>();
    try (Stream<String> lines = Files.lines(table)) {
      lines.forEach(line -> {
        // Domain, host, feed, time, worst time, on the Tranco list, hosting.
        String[] f = line.split("\t", -1);
        Listed l = domains.computeIfAbsent(f[0], d -> new Listed());
        l.feeds.add(Feed.valueOf(f[2]));
        l.earliest = Math.min(l.earliest, Long.parseLong(f[3]));
        l.popular = f[5].equals("1");
        l.hosting = f[6].equals("1");
      });
    }
    Map<Feed, Total> byFeed = new EnumMap<>(Feed.class);
    for (Feed feed : Feed.values()) {
      byFeed.put(feed, NONE);
    }
    Total main = NONE;
    Total certPolskaOnly = NONE;
    for (Listed l : domains.values()) {
      if (l.popular || l.earliest < since.toEpochMilli() || l.earliest >= until.toEpochMilli()) {
        continue;
      }
      l.feeds.forEach(feed -> byFeed.computeIfPresent(feed, (x, t) -> t.plus(l.hosting)));
      if (l.feeds.equals(EnumSet.of(Feed.CERTPL))) {
        certPolskaOnly = certPolskaOnly.plus(l.hosting);
      } else {
        main = main.plus(l.hosting);
      }
    }
    return new EvalCount(since, until, byFeed, main, certPolskaOnly);
  }

  public double days() {
    return Duration.between(since, until).toMillis() / 86_400_000.0;
  }

  /** The totals, and each of them for a whole day. There is no verdict: a few hours prove none. */
  public ObjectNode toJson() {
    ObjectNode doc =
        new ObjectMapper()
            .createObjectNode()
            .put("kind", "eval_count")
            .put("since", since.toString())
            .put("until", until.toString())
            .put("days", round(days()));
    put(doc.putObject("main_group"), main);
    put(doc.putObject("cert_polska_only"), certPolskaOnly);
    ObjectNode feeds = doc.putObject("by_source");
    byFeed.forEach((feed, total) -> put(feeds.putObject(feed.name()), total));
    return doc;
  }

  private void put(ObjectNode node, Total t) {
    node.put("own", t.own())
        .put("hosting", t.hosting())
        .put("own_per_day", round(t.own() / days()))
        .put("hosting_per_day", round(t.hosting() / days()));
  }

  private static double round(double value) {
    return Math.round(value * 100) / 100.0;
  }
}
