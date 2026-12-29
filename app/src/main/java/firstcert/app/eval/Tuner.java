package firstcert.app.eval;

import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.app.pipeline.JdbcAlertSink;
import firstcert.core.match.BrandIndex;
import firstcert.core.match.MatchType;
import firstcert.core.score.MatchClass;
import firstcert.core.score.RankWeight;
import firstcert.core.score.Scorer;
import firstcert.core.score.ScorerConfig;
import firstcert.core.watchlist.Brand;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies the four tuning rules of docs/DECISIONS.md (phase 11, with amendment 2) to a downloaded
 * slice, each once and in their order, for one or more rank weights at the same time. The start is
 * always the same (nothing suppressed, no ordinary words, minimum length 6, floor 0.10), whatever
 * the configuration holds now, so the same slice gives the same result.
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

  /** Log entries a day with a match of this class of the brand. */
  public record ClassRate(
      String brand,
      int trancoRank,
      MatchClass matchClass,
      long alertsPerDay,
      double perMillionNames,
      boolean suppressed) {}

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

  /**
   * What does not depend on the rank weight, and the rest for each rank weight.
   *
   * @param suppressed the result of rule 1, the same for every rank weight
   */
  public record Outcome(
      double slicesPerDay,
      Map<String, Long> entries,
      long names,
      long rejectedNames,
      long searchesCutShort,
      List<ClassRate> classes,
      Map<String, Set<MatchClass>> suppressed,
      Map<RankWeight, Variant> variants) {}

  /**
   * What rules 2 to 4 looked at and chose with one rank weight.
   *
   * @param domains the best alert of each registrable domain above the floor, ranked
   */
  public record Variant(
      List<AlertsPerDay> steps,
      List<TokenRate> tokens,
      Set<String> ordinaryWords,
      int approxMinBrandLength,
      List<FloorRow> floors,
      double scoreFloor,
      List<AlertCandidate> top,
      List<AlertCandidate> domains) {}

  private final BrandIndex index;
  private final ScorerConfig config;
  private final List<RankWeight> rankWeights;
  private final List<Slice> slices;
  private final double slicesPerDay;
  private final int threads;

  /**
   * A tuner for one slice of time.
   *
   * @param config gives the weights and keywords, which tuning does not change
   * @param rankWeights the variants to tune
   * @param slices the same time in one or more logs
   */
  public Tuner(
      BrandIndex index,
      ScorerConfig config,
      List<RankWeight> rankWeights,
      List<Slice> slices,
      int threads) {
    this.index = index;
    this.config = config;
    this.rankWeights = List.copyOf(rankWeights);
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

  /** The settings of one rank weight while the rules are applied. */
  private static final class Lane {
    final RankWeight rankWeight;
    Map<String, Set<MatchClass>> suppressed = Map.of();
    Set<String> ordinaryWords = Set.of();
    int approxMin = 6;
    final List<AlertsPerDay> steps = new ArrayList<>();
    List<TokenRate> tokens = List.of();

    Lane(RankWeight rankWeight) {
      this.rankWeight = rankWeight;
    }
  }

  public Outcome tune() throws IOException {
    final long overflowsBefore = index.probeOverflows();
    List<Lane> lanes = rankWeights.stream().map(Lane::new).toList();

    Pass first = pass(lanes, Detail.CLASSES);
    first.addSteps("nothing");
    final long overflows = index.probeOverflows() - overflowsBefore;
    List<ClassRate> classes = classRates(first);
    Map<String, Set<MatchClass>> suppressed = new TreeMap<>();
    for (ClassRate r : classes) {
      if (r.suppressed()) {
        suppressed
            .computeIfAbsent(r.brand(), b -> EnumSet.noneOf(MatchClass.class))
            .add(r.matchClass());
      }
    }
    lanes.forEach(l -> l.suppressed = suppressed);

    Pass second = pass(lanes, Detail.TOKENS);
    second.addSteps("rule 1, stopwords by match class");
    for (LaneCounts c : second.lanes) {
      c.lane.tokens = tokenRates(c);
      c.lane.ordinaryWords =
          c.lane.tokens.stream()
              .filter(TokenRate::ordinaryWord)
              .map(TokenRate::token)
              .collect(Collectors.toCollection(TreeSet::new));
    }

    Pass third = pass(lanes, Detail.NONE);
    third.addSteps("rule 2, ordinary words");
    for (Lane l : lanes) {
      if (l.steps.getLast().approxShare() > APPROX_SHARE) {
        l.approxMin = 7;
      }
    }

    Pass fourth = pass(lanes, Detail.FLOORS);
    fourth.addSteps("rule 3, minimum brand length for APPROX");
    Map<RankWeight, Variant> variants = new EnumMap<>(RankWeight.class);
    for (LaneCounts c : fourth.lanes) {
      variants.put(c.lane.rankWeight, variant(c));
    }
    return new Outcome(
        slicesPerDay,
        fourth.entries(),
        first.names.sum(),
        first.rejectedNames.sum(),
        overflows,
        reported(classes, ClassRate::suppressed, r -> r.alertsPerDay() > STOPWORD_ALERTS_PER_DAY),
        suppressed,
        variants);
  }

  private Variant variant(LaneCounts c) {
    List<FloorRow> floors = c.floors();
    double floor = FIRST_FLOOR_PERCENT / 100.0;
    for (FloorRow row : floors) {
      floor = row.floor();
      if (row.rowsPerDay().getOrDefault(BOTH, 0L) <= MAX_ALERTS_PER_DAY) {
        break;
      }
    }
    double chosen = floor;
    List<AlertCandidate> top = c.top.sorted();
    if (top.size() == TOP && top.getLast().score() >= chosen) {
      throw new IllegalStateException("not every alert above the floor was kept");
    }
    return new Variant(
        c.lane.steps,
        reported(c.lane.tokens, TokenRate::ordinaryWord, t -> false),
        c.lane.ordinaryWords,
        c.lane.approxMin,
        floors,
        chosen,
        top,
        DomainRanking.rank(top.stream().filter(a -> a.score() >= chosen).toList()));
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

  /** Match classes of brands with alerts, the most frequent first. */
  private List<ClassRate> classRates(Pass p) {
    List<ClassRate> out = new ArrayList<>();
    double millions = p.names.sum() / 1e6;
    p.byClass.forEach((c, byBrand) -> {
      for (Brand b : index.watchlist().brands()) {
        long alerts = byBrand.get(b.id());
        if (alerts > 0) {
          boolean over =
              perDay(alerts) > STOPWORD_ALERTS_PER_DAY && b.trancoRank() > STOPWORD_RANK_ABOVE;
          out.add(
              new ClassRate(b.label(), b.trancoRank(), c, perDay(alerts), alerts / millions, over));
        }
      }
    });
    out.sort(
        Comparator.comparingLong(ClassRate::alertsPerDay)
            .reversed()
            .thenComparing(ClassRate::brand)
            .thenComparing(ClassRate::matchClass));
    return out;
  }

  private List<TokenRate> tokenRates(LaneCounts c) {
    List<TokenRate> out = new ArrayList<>();
    c.byToken.forEach((token, count) -> {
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
    CLASSES,
    TOKENS,
    FLOORS
  }

  private Pass pass(List<Lane> lanes, Detail detail) throws IOException {
    Pass pass = new Pass(lanes, detail);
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
    final Detail detail;
    final LongAdder names = new LongAdder();
    final LongAdder rejectedNames = new LongAdder();
    final AtomicLongArray entries = new AtomicLongArray(slices.size());
    final List<LaneCounts> lanes;

    /** Filled only for CLASSES. */
    final Map<MatchClass, AtomicLongArray> byClass = new EnumMap<>(MatchClass.class);

    Pass(List<Lane> lanes, Detail detail) {
      this.detail = detail;
      this.lanes = lanes.stream().map(LaneCounts::new).toList();
      for (MatchClass c : MatchClass.values()) {
        byClass.put(c, new AtomicLongArray(index.watchlist().brands().size()));
      }
    }

    void addSteps(String after) {
      lanes.forEach(c -> c.lane.steps.add(c.alertsPerDay(after)));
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
      // Which matches there are is the same for every lane.
      CertificateMatcher.Search search = lanes.getFirst().matcher.search(e.names());
      entries.incrementAndGet(log);
      names.add(search.names().searched());
      rejectedNames.add(search.names().rejected());
      if (detail == Detail.CLASSES) {
        Scorer scorer = lanes.getFirst().scorer;
        Set<ClassOfBrand> found = new HashSet<>();
        search.forEach((n, m) -> found.add(new ClassOfBrand(m.brandId(), scorer.matchClass(n, m))));
        found.forEach(
            f -> Objects.requireNonNull(byClass.get(f.matchClass())).incrementAndGet(f.brandId()));
      }
      for (LaneCounts lane : lanes) {
        lane.add(log, logName, e, search, detail);
      }
    }

    Map<String, Long> entries() {
      Map<String, Long> out = new LinkedHashMap<>();
      for (int log = 0; log < slices.size(); log++) {
        out.put(slices.get(log).log(), entries.get(log));
      }
      return out;
    }
  }

  private record ClassOfBrand(int brandId, MatchClass matchClass) {}

  /** What a pass counts for one rank weight. */
  private final class LaneCounts {
    final Lane lane;
    final Scorer scorer;
    final CertificateMatcher matcher;
    final List<Map<MatchType, LongAdder>> byType = new ArrayList<>();
    final Map<String, LongAdder> byToken = new ConcurrentHashMap<>();
    final AtomicLongArray byFloor = new AtomicLongArray(slices.size() * floorCount());

    /** Registrable domain to its best score in each log; 0 without an alert there. */
    final Map<String, double[]> best = new ConcurrentHashMap<>();

    final TopAlerts top = new TopAlerts(TOP);

    LaneCounts(Lane lane) {
      this.lane = lane;
      this.scorer =
          new Scorer(
              config.withTuning(
                  lane.rankWeight,
                  lane.suppressed,
                  lane.ordinaryWords,
                  lane.approxMin,
                  FIRST_FLOOR_PERCENT / 100.0),
              index.watchlist());
      this.matcher = new CertificateMatcher(index, scorer);
      for (int log = 0; log < slices.size(); log++) {
        byType.add(new ConcurrentHashMap<>());
      }
    }

    void add(
        int log, String logName, SliceEntry e, CertificateMatcher.Search search, Detail detail) {
      List<AlertCandidate> matches = new ArrayList<>();
      matcher.score(logName, e.index(), e.leafHash(), e.timeMillis(), search, matches);
      matches.removeIf(a -> a.score() <= 0); // ignored by the scorer
      if (matches.isEmpty()) {
        return;
      }
      for (AlertCandidate a : JdbcAlertSink.onePerCertificateAndBrand(matches)) {
        count(byType.get(log), a.requireMatch().type());
        switch (detail) {
          case NONE, CLASSES -> {}
          case TOKENS -> {
            if (a.requireMatch().type() != MatchType.EXACT) {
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
