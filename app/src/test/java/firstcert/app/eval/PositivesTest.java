package firstcert.app.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;

import firstcert.app.eval.Positives.Counts;
import firstcert.app.eval.Positives.Feed;
import firstcert.app.eval.Tuner.Slice;
import firstcert.core.watchlist.TrancoList;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PositivesTest {
  private static final String ROWS =
      "host,url_sha256,first_seen,polled_at,scheduled_at,ct_only,company,source_version\n";
  private static final long THREE_AM = Instant.parse("2026-12-10T03:00:00Z").toEpochMilli();

  private final Path dir;

  PositivesTest(@TempDir Path dir) {
    this.dir = dir;
  }

  private void feed(String store, String source, String content) throws IOException {
    Path file = dir.resolve(store).resolve("data").resolve(source).resolve("2026-12-25/1552.csv");
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
  }

  private static String row(String host, String firstSeen, String polledAt, String ctOnly) {
    return String.join(",", host, "0", firstSeen, polledAt, polledAt, ctOnly, "\"A, B\"", "\n");
  }

  @Test
  void countsAndExclusions() throws IOException {
    String first = "2026-12-25T16:00:00Z";
    String later = "2026-12-26T16:00:00Z";
    String polls =
        "scheduled_at,polled_at,source,status,rows_feed,rows_new,backfill,resolution_s\n";
    for (String store : List.of("public", "private")) {
      Files.createDirectories(dir.resolve(store).resolve("data"));
    }
    Files.writeString(dir.resolve("public/data/polls.csv"), polls);
    Files.writeString(
        dir.resolve("private/data/polls.csv"),
        polls
            + first
            + ","
            + first
            + ",openphish,ok,1,1,true,\n"
            + later
            + ","
            + later
            + ",openphish,ok,1,1,false,\n");
    feed(
        "public",
        "certpl",
        ROWS
            + row("polish.com", "2026-12-11T00:00:00Z", first, "")
            + row("a.shared.com", "2026-12-12T00:00:00Z", first, "")
            + row("too-old.com", "2026-12-09T23:59:59Z", first, "")
            + row("too-new.com", "2026-12-28T00:00:00Z", first, "")
            + row("no-certificate.com", "2026-12-11T00:00:00Z", first, "")
            + row("before-certificate.com", "2026-12-10T02:59:59Z", first, "")
            + row("popular.org", "2026-12-11T00:00:00Z", first, ""));
    feed("public", "phishunt", ROWS + row("ct-only.com", "2026-12-11T00:00:00Z", first, "true"));
    feed(
        "private",
        "phishtank",
        ROWS
            + row("b.shared.com", "2026-12-13T00:00:00Z", first, "")
            // Listed first by a feed long before.
            + row("known.com", "2024-01-01T00:00:00Z", first, ""));
    feed(
        "private",
        "openphish",
        ROWS
            + row("unknown-date.com", "", first, "")
            + row("known-date.com", "", later, "")
            + row("known.com", "", later, ""));
    feed("private", "phishstats", ROWS + row("192.0.2.1", "2026-12-11T00:00:00Z", first, ""));
    feed(
        "private",
        "phishstats_titles",
        "host,url_sha256,first_seen,title,polled_at\n"
            + "titled.com,0,2026-12-14T00:00:00Z,\"Log in, now, or, never, at all\","
            + first
            + "\n");

    Path file = dir.resolve("a.slice.gz");
    List<String> hosts =
        List.of(
            "www.polish.com",
            "shared.com",
            "too-old.com",
            "too-new.com",
            "before-certificate.com",
            "popular.org",
            "ct-only.com",
            "known.com",
            "unknown-date.com",
            "*.known-date.com",
            "titled.com");
    try (SliceFile.Writer w = new SliceFile.Writer(Files.newOutputStream(file), "log", 0, 1)) {
      w.write(new SliceEntry(0, THREE_AM, new byte[32], hosts));
      w.write(
          new SliceEntry(
              1, THREE_AM + 10 * 3_600_000, new byte[32], List.of("no-certificate.com")));
      w.finish(0);
    }
    Path csv = dir.resolve("list.csv.gz");
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(csv))) {
      out.write("1,popular.org\r\n".getBytes(StandardCharsets.UTF_8));
    }
    Slice slice =
        new Slice("log", List.of(file), Positives.FROM.toEpochMilli(), THREE_AM + 3 * 3_600_000);

    Positives p =
        Positives.find(
            dir.resolve("public"), dir.resolve("private"), TrancoList.read(csv), List.of(slice), 2);
    assertEquals(
        new Counts(
            6,
            1,
            1,
            4,
            3,
            Map.of(Feed.CERTPL, 2, Feed.PHISHTANK, 1, Feed.OPENPHISH, 1, Feed.PHISHSTATS, 1)),
        p.counts());
    assertEquals(
        new VariantChoice.Hits(3, 2),
        p.among(
            List.of(
                "polish.com",
                "shared.com",
                "shared.com",
                "titled.com",
                "before-certificate.com",
                "other.com")));
  }
}
