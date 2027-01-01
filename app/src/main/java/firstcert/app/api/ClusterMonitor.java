package firstcert.app.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import firstcert.app.db.ClusterQueries;
import firstcert.app.db.ClusterQueries.JobRow;
import firstcert.app.db.ClusterQueries.UnitRow;
import firstcert.app.db.DbException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.zip.GZIPOutputStream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The state of a job for everybody who watches it. However many ask, the database is read once a
 * second for each job at most, also while it does not answer, and the speeds come from these shared
 * readings. Thread-safe.
 */
final class ClusterMonitor {
  private static final Logger LOG = LoggerFactory.getLogger(ClusterMonitor.class);

  private static final long INTERVAL = Duration.ofSeconds(1).toNanos();

  /** A page that asks every second may be a little early; it waits instead of getting old data. */
  private static final long EARLY = Duration.ofMillis(100).toNanos();

  /** Jobs that can be watched at once by their number. */
  private static final int MAX_JOBS = 4;

  private static final long IDLE = Duration.ofSeconds(10).toNanos();

  /** Speeds are the mean of about this time, because a worker commits in steps. */
  private static final Duration WINDOW = Duration.ofSeconds(5);

  /** More jobs are asked for than the database should be read for. */
  static final class TooManyJobsException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  /** A JSON document, as it is and compressed. */
  static final class Body {
    private final byte[] plain;
    private final byte[] gzip;

    private Body(ObjectNode json) {
      try {
        plain = Responses.MAPPER.writeValueAsBytes(json);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream zip = new GZIPOutputStream(out)) {
          zip.write(plain);
        }
        gzip = out.toByteArray();
      } catch (JsonProcessingException e) {
        throw new IllegalStateException("cannot write a snapshot as JSON", e);
      } catch (IOException e) {
        throw new UncheckedIOException(e); // cannot happen in memory
      }
    }

    byte[] bytes(boolean compressed) {
      return compressed ? gzip : plain;
    }
  }

  /** Entries that each worker has committed since the first reading. */
  private record Sample(Instant at, Map<String, Long> entries) {}

  /** What is remembered about one job between two readings. */
  private static final class Watch {
    final Map<String, Integer> numbers = new HashMap<>();
    final Map<Long, Long> progress = new HashMap<>();
    final Deque<Sample> samples = new ArrayDeque<>();
    long readAt;
    long usedAt;
    Optional<Body> body = Optional.empty();
    boolean read;
  }

  private final ClusterQueries queries;
  private final KillTests killTests;

  @GuardedBy("this")
  private final Map<Long, Watch> watches = new HashMap<>();

  @GuardedBy("this")
  private Optional<Long> newest = Optional.empty();

  @GuardedBy("this")
  private boolean newestRead;

  @GuardedBy("this")
  private long newestReadAt;

  @GuardedBy("this")
  private @Nullable DbException failure;

  @GuardedBy("this")
  private long failedAt;

  ClusterMonitor(ClusterQueries queries, KillTests killTests) {
    this.queries = queries;
    this.killTests = killTests;
  }

  /**
   * The newest job; a document without a job if there is none.
   *
   * @throws DbException if the database did not answer within the last second
   */
  synchronized Body newest() {
    if (isDue(newestRead, newestReadAt)) {
      long now = System.nanoTime();
      newest = read(queries::newestJob);
      newestRead = true;
      newestReadAt = now;
    }
    return newest.flatMap(id -> job(id, false)).orElseGet(() -> new Body(withoutJob()));
  }

  /**
   * This job; empty if it does not exist.
   *
   * @throws DbException if the database did not answer within the last second
   * @throws TooManyJobsException if other jobs are being watched already
   */
  synchronized Optional<Body> job(long id) {
    return job(id, true);
  }

  @GuardedBy("this")
  private Optional<Body> job(long id, boolean limited) {
    Watch w = watches.get(id);
    if (w == null) {
      long now = System.nanoTime();
      watches.values().removeIf(other -> now - other.usedAt > IDLE);
      if (limited && watches.size() >= MAX_JOBS) {
        throw new TooManyJobsException();
      }
      w = new Watch();
      watches.put(id, w);
    }
    w.usedAt = System.nanoTime();
    if (isDue(w.read, w.readAt)) {
      long now = System.nanoTime();
      Optional<JobRow> row = read(() -> queries.job(id));
      if (row.isPresent()) {
        JobRow job = row.get();
        Optional<Long> audited =
            job.finishedAt() == null ? Optional.empty() : read(queries::lastAuditedJob);
        w.body = Optional.of(new Body(json(job, w, audited)));
      } else {
        w.body = Optional.empty();
      }
      w.read = true;
      w.readAt = now;
    }
    return w.body;
  }

  /** Whether to read again. Waits for the moment if it is close. */
  private static boolean isDue(boolean read, long readAt) {
    long left = INTERVAL - (System.nanoTime() - readAt);
    if (!read || left <= 0) {
      return true;
    }
    if (left > EARLY) {
      return false;
    }
    try {
      Thread.sleep(Duration.ofNanos(left));
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** A failure is the answer for a second, or everybody would wait for the same timeout in turn. */
  @GuardedBy("this")
  private <T> T read(Supplier<T> query) {
    DbException last = failure;
    if (last != null && System.nanoTime() - failedAt < INTERVAL) {
      throw last;
    }
    try {
      T result = query.get();
      failure = null;
      return result;
    } catch (DbException e) {
      if (last == null) {
        LOG.error("cannot read the state of the cluster", e);
      }
      failure = e;
      failedAt = System.nanoTime();
      throw e;
    }
  }

  private static ObjectNode withoutJob() {
    ObjectNode body = Responses.MAPPER.createObjectNode();
    body.putNull("job").put("taken_at", Instant.now().toString());
    body.putArray("workers");
    body.putArray("units");
    body.putObject("counters").put("units_taken_over", 0).put("rejected", 0);
    body.putNull("audit").putNull("last_audited_job");
    return body;
  }

  private ObjectNode json(JobRow job, Watch w, Optional<Long> lastAudited) {
    for (UnitRow u : job.units()) {
      // Ordered by unit, so that the same job gives the same numbers after a restart too.
      if (u.owner() != null) {
        w.numbers.putIfAbsent(u.owner(), w.numbers.size() + 1);
      }
    }
    ObjectNode body = Responses.MAPPER.createObjectNode();
    ObjectNode o = body.putObject("job");
    o.put("id", job.id()).put("kind", job.kind()).put("created_at", job.createdAt().toString());
    o.put("finished_at", job.finishedAt() == null ? null : job.finishedAt().toString());
    body.put("taken_at", job.at().toString());
    workers(body.putArray("workers"), job, w);
    ArrayNode units = body.putArray("units");
    for (UnitRow u : job.units()) {
      ObjectNode x = units.addObject();
      x.put("id", u.id()).put("log", u.log()).put("start", u.start()).put("end", u.end());
      x.put("done_upto", u.doneUpto()).put("owner", name(u, w)).put("epoch", u.epoch());
      x.put("state", u.state());
    }
    // The first claim gives a unit epoch 1, every later one means that somebody took it over.
    body.putObject("counters")
        .put("units_taken_over", job.units().stream().filter(u -> u.epoch() > 1).count())
        .put("rejected", job.units().stream().mapToLong(UnitRow::rejected).sum());
    audit(body, job);
    body.put("last_audited_job", lastAudited.orElse(null));
    return body;
  }

  private static @Nullable String name(UnitRow u, Watch w) {
    return u.owner() == null ? null : "worker " + w.numbers.get(u.owner());
  }

  /** Owners are host names or addresses; only their numbers leave the server. */
  private static void workers(ArrayNode workers, JobRow job, Watch w) {
    Map<String, Long> speeds = speeds(job, w);
    Map<String, List<UnitRow>> owned = new HashMap<>();
    for (UnitRow u : job.units()) {
      if (u.owner() != null) {
        owned.computeIfAbsent(u.owner(), k -> new ArrayList<>()).add(u);
      }
    }
    owned.entrySet().stream()
        .sorted(Comparator.comparing(e -> w.numbers.getOrDefault(e.getKey(), 0)))
        .forEach(e -> {
          List<UnitRow> units = e.getValue();
          Instant beat =
              units.stream()
                  .map(UnitRow::beat)
                  .filter(b -> b != null)
                  .max(Comparator.naturalOrder())
                  .orElse(null);
          ObjectNode o = workers.addObject();
          o.put("id", "worker " + w.numbers.get(e.getKey()));
          o.put("entries_per_s", speeds.get(e.getKey()));
          o.put("units_held", count(units, "leased")).put("units_expired", count(units, "expired"));
          o.put("last_heartbeat", beat == null ? null : beat.toString());
          o.put(
              "heartbeat_age_s",
              beat == null
                  ? null
                  : Math.max(0, Duration.between(beat, job.at()).toMillis()) / 1000.0);
        });
  }

  private static long count(List<UnitRow> units, String state) {
    return units.stream().filter(u -> u.state().equals(state)).count();
  }

  /** Entries a second of each worker; nothing after the first reading. */
  private static Map<String, Long> speeds(JobRow job, Watch w) {
    Sample last = w.samples.peekLast();
    if (last != null && Duration.between(last.at(), job.at()).compareTo(WINDOW) > 0) {
      w.samples.clear(); // nobody has looked for a while
      last = null;
    }
    Map<String, Long> entries = new HashMap<>(last == null ? Map.of() : last.entries());
    for (UnitRow u : job.units()) {
      long before = w.progress.getOrDefault(u.id(), u.start());
      w.progress.put(u.id(), u.doneUpto());
      if (last != null && u.owner() != null) {
        entries.merge(u.owner(), u.doneUpto() - before, Long::sum);
      }
    }
    w.samples.addLast(new Sample(job.at(), entries));
    // The first sample stays the newest one that is at least as old as the window.
    while (w.samples.size() > 2
        && Duration.between(w.samples.stream().skip(1).findFirst().orElseThrow().at(), job.at())
                .compareTo(WINDOW)
            >= 0) {
      w.samples.removeFirst();
    }
    Sample first = w.samples.getFirst();
    long millis = Duration.between(first.at(), job.at()).toMillis();
    Map<String, Long> speeds = new HashMap<>();
    if (millis > 0) {
      entries.forEach((owner, n) ->
          speeds.put(
              owner, Math.round((n - first.entries().getOrDefault(owner, 0L)) * 1000.0 / millis)));
    }
    return speeds;
  }

  /** What the last audit has left in {@code unit_audits}. Gaps are counted as the Auditor does. */
  private void audit(ObjectNode body, JobRow job) {
    long audited = job.units().stream().filter(u -> u.rootOk() != null).count();
    if (audited == 0) {
      body.putNull("audit");
      return;
    }
    long gaps = job.units().stream().filter(u -> !u.complete()).count();
    Map<String, Long> ends = new LinkedHashMap<>();
    for (UnitRow u : job.units().stream().sorted(Comparator.comparing(UnitRow::start)).toList()) {
      Long expected = ends.put(u.log(), u.end());
      if (expected != null && expected != u.start()) {
        gaps++;
      }
    }
    Instant at =
        job.units().stream()
            .map(UnitRow::auditedAt)
            .filter(t -> t != null)
            .max(Comparator.naturalOrder())
            .orElseThrow();
    body.putObject("audit")
        .put("units", job.units().size())
        .put("units_audited", audited)
        .put(
            "units_root_ok",
            job.units().stream().filter(u -> Boolean.TRUE.equals(u.rootOk())).count())
        .put("gaps", gaps)
        .put("audited_at", at.toString())
        .put("digest_match", killTests.digestMatch(job));
  }
}
