package firstcert.app.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.app.eval.EvalCount.Total;
import firstcert.app.eval.Positives.Feed;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EvalCountTest {
  private static final Instant SINCE = Instant.parse("2027-01-01T00:00:00Z");
  private static final Instant UNTIL = Instant.parse("2027-01-01T12:00:00Z");

  /** As {@link ListingTable} writes it; the hour is counted from the start of the window. */
  private static String line(
      String domain, String host, Feed feed, int hour, int popular, int shared) {
    long time = SINCE.toEpochMilli() + hour * 3_600_000L;
    return String.join(
        "\t", domain, host, feed.name(), "" + time, "" + time, "" + popular, "" + shared);
  }

  @Test
  void countsEachDomainOnceIfItWasFirstListedInTheWindow(@TempDir Path dir) throws IOException {
    Path table = dir.resolve("listings.tsv");
    Files.write(
        table,
        List.of(
            line("two-hosts.com", "a.two-hosts.com", Feed.OPENPHISH, 1, 0, 0),
            line("two-hosts.com", "b.two-hosts.com", Feed.OPENPHISH, 2, 0, 0),
            line("two-feeds.com", "two-feeds.com", Feed.PHISHUNT, 1, 0, 0),
            line("two-feeds.com", "two-feeds.com", Feed.CERTPL, 3, 0, 0),
            line("x.vercel.app", "x.vercel.app", Feed.OPENPHISH, 0, 0, 1),
            line("polish.pl", "polish.pl", Feed.CERTPL, 5, 0, 0),
            // Known before the window by another feed, popular, or listed after the last poll.
            line("old.com", "old.com", Feed.CERTPL, -1, 0, 0),
            line("old.com", "old.com", Feed.OPENPHISH, 1, 0, 0),
            line("popular.com", "popular.com", Feed.PHISHTANK, 1, 1, 0),
            line("late.com", "late.com", Feed.PHISHTANK, 12, 0, 0)));
    EvalCount c = EvalCount.of(table, SINCE, UNTIL);
    assertEquals(new Total(2, 1), c.main());
    assertEquals(new Total(1, 0), c.certPolskaOnly());
    assertEquals(
        Map.of(
            Feed.PHISHSTATS, new Total(0, 0),
            Feed.PHISHUNT, new Total(1, 0),
            Feed.PHISHTANK, new Total(0, 0),
            Feed.OPENPHISH, new Total(1, 1),
            Feed.CERTPL, new Total(2, 0)),
        c.byFeed());
    assertEquals(0.5, c.days());
    String json = c.toJson().toString();
    assertEquals(4.0, c.toJson().at("/main_group/own_per_day").asDouble(), json);
    assertEquals(-1, json.indexOf(".com"), "totals only");
  }

  @Test
  void refusesAWindowWithoutAnyPoll(@TempDir Path dir) {
    assertThrows(
        IllegalArgumentException.class, () -> EvalCount.of(dir.resolve("none"), UNTIL, SINCE));
  }
}
