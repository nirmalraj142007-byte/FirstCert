package firstcert.app.eval;

import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.app.pipeline.JdbcAlertSink;
import firstcert.core.match.BrandIndex;
import firstcert.core.match.MatchType;
import firstcert.core.score.Scorer;
import firstcert.core.score.ScorerConfig;
import firstcert.core.watchlist.Brand;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies the four tuning rules of docs/DECISIONS.md (phase 11) to a downloaded slice, each once
 * and in their order. The start is always the same (no stopwords, no ordinary words, minimum length
 * 6, floor 0.10), whatever the configuration holds now, so the same slice gives the same result.
 *
 * <p>An alert is what the pipeline would store: the best match of one brand in one log entry.
 */
public final class Tuner {
  private static final Logger LOG = LoggerFactory.getLogger(Tuner.class);

  // The rules' numbers. They were fixed before any result was seen: never change them.
  static final long STOPWORD_ALERTS_PER_DAY = 2_000;
  static final int STOPWORD_RANK_ABOVE = 1_000;
  static final long ORDINARY_WORD_ALERTS_PER_DAY = 2_000;
  static final double APPROX_SHARE = 0.5;
  static final long MAX_ALERTS_PER_DAY = 50_000;
  static final int FIRST_FLOOR_PERCENT = 10;
  static final int FLOOR_STEP_PERCENT = 5;

  /** The highest possible score is 1.45. */
  private static final int LAST_FLOOR_PERCENT = 150;

  /** How many brands and tokens are reported besides those over a limit. */
  private static final int REPORTED = 100;

  private static final int TOP = 20_000;

  /**
   * The downloaded entries of one log.
   *
   * @param fromMillis entries with an earlier timestamp are left out
   * @param toMillis entries with this timestamp or a later one are left out
   */
  public record Slice(String log, List<Path> files, long fromMillis, long toMillis) {
    public Slice {
      files = List.copyOf(files);
    }
  }

  /** Alerts a day, for each log and both, by type. */
  public record AlertsPerDay(
      String after, Map<String, Map<MatchType, Long>> perLog, Map<MatchType, Long> both) {
    public long total() {
      return both.values().stream().mapToLong(Long::longValue).sum();
    }

    /** Share of APPROX alerts among all. */
    public double approxShare() {
      long total = total();
      return total == 0 ? 0 : (double) both.getOrDefault(MatchType.APPROX, 0L) / total;
    }
  }

  public record BrandRate(
      String brand, int trancoRank, long alertsPerDay, double perMillionNames, boolean stopword) {}

  public record TokenRate(String token, long alertsPerDay, boolean ordinaryWord) {}

  /**
   * What a floor leaves.
   *
   * @param rowsPerDay for each log and "both"
   * @param domainsInSlice distinct registrable domains in the slice; a whole day has at least as
   *     many, and at most as many times more as the day is longer
   */
  public record FloorRow(
      double floor, Map<String, Long> rowsPerDay, Map<String, Long> domainsInSlice) {}

  /** Every number that the rules looked at, and what they chose. */
  public record Outcome(
      double slicesPerDay,
      Map<String, Long> entries,
      long names,
      long rejectedNames,
      List<AlertsPerDay> steps,
      List<BrandRate> brands,
      List<TokenRate> tokens,
      Set<String> stopwords,
      Set<String> ordinaryWords,
      int approxMinBrandLength,
      List<FloorRow> floors,
      double scoreFloor,
      long searchesCutShort,
      List<AlertCandidate> top) {}

  private final BrandIndex index;
  private final ScorerConfig config;
  private final List<Slice> slices;
  private final double slicesPerDay;
  private final int threads;

  /**
   * A tuner for one slice of time.
   *
   * @param config gives the weights and keywords, which tuning does not change
   * @param slices the same time in one or more logs
   */
  public Tuner(BrandIndex index, ScorerConfig config, List<Slice> slices, int threads) {
    this.index = index;
    this.config = config;
    this.slices = List.copyOf(slices);
    Slice first = slices.getFirst();
    long millis = first.toMillis() - first.fromMillis();
    for (Slice s : slices) {
      if (s.fromMillis() != first.fromMillis() || s.toMillis() != first.toMillis()) {
        throw new IllegalArgumentException("the slices are of different times");
      }
    }
    this.slicesPerDay = 86_400_000.0 / millis;
    this.threads = threads;
  }

  public Outcome tune() throws IOException {
    final long overflowsBefore = index.probeOverflows();
    int approxMin = 6;
    double floor = FIRST_FLOOR_PERCENT / 100.0;
    List<AlertsPerDay> steps = new ArrayList<>();

    Pass first = pass(Set.of(), Set.of(), approxMin, Detail.BRANDS);
    steps.add(first.alertsPerDay("nothing"));
    List<BrandRate> brands = brandRates(first);
    Set<String> stopwords = new TreeSet<>();
    brands.stream().filter(BrandRate::stopword).forEach(b -> stopwords.add(b.brand()));
    final long overflows = index.probeOverflows() - overflowsBefore;

    Pass second = pass(stopwords, Set.of(), approxMin, Detail.TOKENS);
    steps.add(second.alertsPerDay("rule 1, stopword brands"));
    List<TokenRate> tokens = tokenRates(second);
    Set<String> ordinaryWords = new TreeSet<>();
    tokens.stream().filter(TokenRate::ordinaryWord).forEach(t -> ordinaryWords.add(t.token()));

    Pass third = pass(stopwords, ordinaryWords, approxMin, Detail.NONE);
    AlertsPerDay beforeLength = third.alertsPerDay("rule 2, ordinary words");
    steps.add(beforeLength);
    if (beforeLength.approxShare() > APPROX_SHARE) {
      approxMin = 7;
    }

    Pass fourth = pass(stopwords, ordinaryWords, approxMin, Detail.FLOORS);
    steps.add(fourth.alertsPerDay("rule 3, minimum brand length for APPROX"));
    List<FloorRow> floors = fourth.floors();
    for (FloorRow row : floors) {
      floor = row.floor();
      if (row.rowsPerDay().getOrDefault(BOTH, 0L) <= MAX_ALERTS_PER_DAY) {
        break;
      }
    }
    return new Outcome(
        slicesPerDay,
        fourth.entries(),
        first.names.sum(),
        first.rejectedNames.sum(),
        steps,
        reported(brands, BrandRate::stopword, b -> b.alertsPerDay() > STOPWORD_ALERTS_PER_DAY),
        reported(tokens, TokenRate::ordinaryWord, t -> false),
        stopwords,
        ordinaryWords,
        approxMin,
        floors,
        floor,
        overflows,
        fourth.top.sorted());
  }

  static final String BOTH = "both";

  private static <T> List<T> reported(
      List<T> sorted, Predicate<T> chosen, Predicate<T> alsoReported) {
    List<T> out = new ArrayList<>();
    for (int i = 0; i < sorted.size(); i++) {
      T t = sorted.get(i);
      if (i < REPORTED || chosen.test(t) || alsoReported.test(t)) {
        out.add(t);
      }
    }
    return out;
  }

  private long perDay(long inSlice) {
    return Math.round(inSlice * slicesPerDay);
  }

  /** Brands with alerts, the most frequent first. */
  private List<BrandRate> brandRates(Pass p) {
    List<BrandRate> out = new ArrayList<>();
    double millions = p.names.sum() / 1e6;
    for (Brand b : index.watchlist().brands()) {
      long alerts = p.byBrand.get(b.id());
      if (alerts > 0) {
        out.add(
            new BrandRate(
                b.label(),
                b.trancoRank(),
                perDay(alerts),
                alerts / millions,
                perDay(alerts) > STOPWORD_ALERTS_PER_DAY && b.trancoRank() > STOPWORD_RANK_ABOVE));
      }
    }
    out.sort(
        Comparator.comparingLong(BrandRate::alertsPerDay)
            .reversed()
            .thenComparing(BrandRate::brand));
    return out;
  }

  private List<TokenRate> tokenRates(Pass p) {
    List<TokenRate> out = new ArrayList<>();
    p.byToken.forEach((token, count) -> {
      long perDay = perDay(count.sum());
      out.add(new TokenRate(token, perDay, perDay > ORDINARY_WORD_ALERTS_PER_DAY));
    });
    out.sort(
        Comparator.comparingLong(TokenRate::alertsPerDay)
            .reversed()
            .thenComparing(TokenRate::token));
    return out;
  }

  /** What a pass counts besides the alerts by type. */
  private enum Detail {
    NONE,
    BRANDS,
    TOKENS,
    FLOORS
  }

  private Pass pass(Set<String> stopwords, Set<String> ordinaryWords, int approxMin, Detail detail)
      throws IOException {
    ScorerConfig c =
        config.withTuning(stopwords, ordinaryWords, approxMin, FIRST_FLOOR_PERCENT / 100.0);
    Pass pass = new Pass(new CertificateMatcher(index, new Scorer(c, index.watchlist())), detail);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      ExecutorCompletionService<Boolean> done = new ExecutorCompletionService<>(pool);
      int files = 0;
      for (int log = 0; log < slices.size(); log++) {
        int logNumber = log;
        for (Path file : slices.get(log).files()) {
          done.submit(() -> pass.read(logNumber, file), true);
          files++;
        }
      }
      for (int i = 1; i <= files; i++) {
        done.take().get();
        if (i % 100 == 0 || i == files) {
          LOG.info("tuning pass {}: {} of {} files", detail, i, files);
        }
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
    return pass;
  }

  /** One run over the slice; filled by several threads. */
  private final class Pass {
    final CertificateMatcher matcher;
    final Detail detail;
    final LongAdder names = new LongAdder();
    final LongAdder rejectedNames = new LongAdder();
    final AtomicLongArray entries = new AtomicLongArray(slices.size());
    final List<Map<MatchType, LongAdder>> byType = new ArrayList<>();
    final AtomicLongArray byBrand;
    final Map<String, LongAdder> byToken = new ConcurrentHashMap<>();
    final AtomicLongArray byFloor = new AtomicLongArray(slices.size() * floorCount());

    /** Registrable domain to its best score in each log; 0 without an alert there. */
    final Map<String, double[]> best = new ConcurrentHashMap<>();

    final TopAlerts top = new TopAlerts(TOP);

    Pass(CertificateMatcher matcher, Detail detail) {
      this.matcher = matcher;
      this.detail = detail;
      for (int log = 0; log < slices.size(); log++) {
        byType.add(new ConcurrentHashMap<>());
      }
      this.byBrand = new AtomicLongArray(index.watchlist().brands().size());
    }

    void read(int log, Path file) {
      Slice slice = slices.get(log);
      try {
        SliceFile.read(
            file,
            slice.log(),
            e -> {
              if (e.timeMillis() >= slice.fromMillis() && e.timeMillis() < slice.toMillis()) {
                add(log, slice.log(), e);
              }
            });
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private void add(int log, String logName, SliceEntry e) {
      List<AlertCandidate> matches = new ArrayList<>();
      CertificateMatcher.Names n =
          matcher.match(logName, e.index(), e.leafHash(), e.timeMillis(), e.names(), matches);
      entries.incrementAndGet(log);
      names.add(n.searched());
      rejectedNames.add(n.rejected());
      matches.removeIf(a -> a.score() <= 0); // ignored by the scorer
      if (matches.isEmpty()) {
        return;
      }
      Collection<AlertCandidate> alerts = JdbcAlertSink.onePerCertificateAndBrand(matches);
      for (AlertCandidate a : alerts) {
        count(byType.get(log), a.match().type());
        switch (detail) {
          case NONE -> {}
          case BRANDS -> byBrand.incrementAndGet(a.match().brandId());
          case TOKENS -> {
            if (a.match().type() != MatchType.EXACT) {
              String token = a.skeleton().substring(a.spanStart(), a.spanEnd());
              count(byToken, token);
            }
          }
          case FLOORS -> addToFloors(log, a);
        }
      }
    }

    private void addToFloors(int log, AlertCandidate a) {
      for (int i = 0; i < floorCount() && a.score() >= floor(i); i++) {
        byFloor.incrementAndGet(log * floorCount() + i);
      }
      if (a.score() >= floor(0)) {
        best.compute(
            a.registrable(),
            (domain, known) -> {
              double[] scores = known == null ? new double[slices.size()] : known;
              scores[log] = Math.max(scores[log], a.score());
              return scores;
            });
        top.add(a);
      }
    }

    AlertsPerDay alertsPerDay(String after) {
      Map<String, Map<MatchType, Long>> perLog = new LinkedHashMap<>();
      Map<MatchType, Long> both = new EnumMap<>(MatchType.class);
      for (int log = 0; log < slices.size(); log++) {
        Map<MatchType, Long> types = new EnumMap<>(MatchType.class);
        for (MatchType t : MatchType.values()) {
          long alerts = perDay(sum(byType.get(log), t));
          types.put(t, alerts);
          both.merge(t, alerts, Long::sum);
        }
        perLog.put(slices.get(log).log(), types);
      }
      return new AlertsPerDay(after, perLog, both);
    }

    Map<String, Long> entries() {
      Map<String, Long> out = new LinkedHashMap<>();
      for (int log = 0; log < slices.size(); log++) {
        out.put(slices.get(log).log(), entries.get(log));
      }
      return out;
    }

    List<FloorRow> floors() {
      List<FloorRow> out = new ArrayList<>();
      for (int i = 0; i < floorCount(); i++) {
        double floor = floor(i);
        Map<String, Long> rows = new LinkedHashMap<>();
        Map<String, Long> domains = new LinkedHashMap<>();
        long sum = 0;
        for (int log = 0; log < slices.size(); log++) {
          int column = log;
          long inSlice = byFloor.get(log * floorCount() + i);
          sum += inSlice;
          rows.put(slices.get(log).log(), perDay(inSlice));
          domains.put(
              slices.get(log).log(),
              best.values().stream().filter(s -> s[column] >= floor).count());
        }
        rows.put(BOTH, perDay(sum));
        domains.put(
            BOTH,
            best.values().stream().filter(s -> Arrays.stream(s).anyMatch(v -> v >= floor)).count());
        out.add(new FloorRow(floor, rows, domains));
      }
      return out;
    }
  }

  private static <K> void count(Map<K, LongAdder> counts, K key) {
    counts.computeIfAbsent(key, k -> new LongAdder()).increment();
  }

  private static <K> long sum(Map<K, LongAdder> counts, K key) {
    LongAdder n = counts.get(key);
    return n == null ? 0 : n.sum();
  }

  private static int floorCount() {
    return (LAST_FLOOR_PERCENT - FIRST_FLOOR_PERCENT) / FLOOR_STEP_PERCENT + 1;
  }

  /** As the decimal number in the configuration file. */
  private static double floor(int i) {
    return (FIRST_FLOOR_PERCENT + i * FLOOR_STEP_PERCENT) / 100.0;
  }
}
