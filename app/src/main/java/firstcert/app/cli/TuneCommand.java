package firstcert.app.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import firstcert.app.config.Config;
import firstcert.app.eval.Positives;
import firstcert.app.eval.SliceFetcher;
import firstcert.app.eval.Tuner;
import firstcert.app.eval.Tuner.Outcome;
import firstcert.app.eval.Tuner.Slice;
import firstcert.app.eval.Tuner.Variant;
import firstcert.app.eval.VariantChoice;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.results.RunInfo;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.MatchClass;
import firstcert.core.score.RankWeight;
import firstcert.core.score.ScorerConfig;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * {@code tune}: applies the tuning rules of scorer V1 to the downloaded slice, prints every number
 * they use and writes them to {@code results/raw/tuning/<run_id>.json}, and the best alerts to
 * {@code build/tuning/top200.csv} and {@code top200_domains.csv} (one alert per registrable
 * domain). Only with {@code --write-config} the result goes into the configuration files.
 *
 * <p>With {@code --feeds-public} and {@code --feeds-private} it tunes all three rank weights and
 * chooses one by {@link VariantChoice}; of the feeds only totals are shown. Without them it tunes
 * the rank weight of the configuration.
 */
final class TuneCommand {
  private static final ObjectMapper JSON =
      new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
  private static final int TOP = 200;

  private TuneCommand() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of("write-config"));
    int threads = a.integer("threads", Runtime.getRuntime().availableProcessors());
    if (threads < 1) {
      throw new Args.UsageException("--threads must be at least 1");
    }
    Path scorer = Path.of(a.get("scorer", "config/scorer-v1.json"));
    // Before the configuration changes, or the commit would count as dirty.
    RunInfo run = RunInfo.create(Config.fromEnv(System.getenv()));
    try {
      List<Slice> slices = slices(Path.of(a.get("slice", "build/tuning/slice")));
      BrandIndex index = MatchCommand.index(a);
      ScorerConfig config = ScorerConfig.load(scorer);
      Positives positives = positives(a, slices, threads);
      if (positives != null) {
        out.println("positives\t" + positives.counts());
      }
      List<RankWeight> rankWeights =
          positives == null ? List.of(config.rankWeight()) : List.of(RankWeight.values());
      Outcome o = new Tuner(index, config, rankWeights, slices, threads).tune();
      Map<RankWeight, VariantChoice.Hits> hits = new EnumMap<>(RankWeight.class);
      RankWeight chosen = config.rankWeight();
      if (positives != null) {
        o.variants().forEach((w, v) -> hits.put(w, positives.among(firstDomains(v))));
        chosen = VariantChoice.choose(hits, positives.counts().kept());
      }
      print(o, index, hits, chosen, out);
      Variant variant = Objects.requireNonNull(o.variants().get(chosen));

      Path csvDir = Path.of(a.get("csv-out", "build/tuning"));
      Files.createDirectories(csvDir);
      writeCsv(csvDir.resolve("top200.csv"), variant.top().stream().limit(TOP).toList(), index);
      for (Map.Entry<RankWeight, Variant> v : o.variants().entrySet()) {
        List<AlertCandidate> domains = v.getValue().domains().stream().limit(TOP).toList();
        writeCsv(csvDir.resolve("top200_domains_" + v.getKey() + ".csv"), domains, index);
        if (v.getKey() == chosen) {
          writeCsv(csvDir.resolve("top200_domains.csv"), domains, index);
        }
      }

      if (a.flag("write-config")) {
        writeConfig(scorer, chosen, o.suppressed(), variant);
      }
      Path results = Path.of(a.get("out", "results/raw/tuning")).resolve(run.runId() + ".json");
      Files.createDirectories(results.getParent());
      Map<String, Object> doc =
          document(o, run, slices, index, chosen, ScorerConfig.load(scorer).sha256());
      if (positives != null) {
        doc.put("positives", positives.counts());
        doc.put("positives_in_first_" + VariantChoice.DOMAINS + "_domains", hits);
        doc.put("feeds_public_commit", RunInfo.headOf(Path.of(a.required("feeds-public"))));
        doc.put("feeds_private_commit", RunInfo.headOf(Path.of(a.required("feeds-private"))));
      }
      JSON.writeValue(results.toFile(), doc);
      out.println("results\t" + results);
    } catch (IOException e) {
      throw new UncheckedIOException("tuning failed", e);
    }
  }

  /** Null without the options for the feeds. */
  private static @Nullable Positives positives(Args a, List<Slice> slices, int threads)
      throws IOException {
    if (a.get("feeds-public") == null && a.get("feeds-private") == null) {
      return null;
    }
    Path json = Path.of(a.get("watchlist", WatchlistCommand.DEFAULT_WATCHLIST));
    return Positives.find(
        Path.of(a.required("feeds-public")),
        Path.of(a.required("feeds-private")),
        TrancoList.read(Watchlist.load(json).trancoFile(json)),
        slices,
        threads);
  }

  private static List<String> firstDomains(Variant v) {
    return v.domains().stream()
        .limit(VariantChoice.DOMAINS)
        .map(AlertCandidate::registrable)
        .toList();
  }

  /** Every log directory with a complete download. */
  static List<Slice> slices(Path dir) throws IOException {
    List<Path> logs;
    try (Stream<Path> entries = Files.list(dir)) {
      logs = entries.filter(Files::isDirectory).sorted().toList();
    }
    List<Slice> slices = new ArrayList<>();
    for (Path log : logs) {
      JsonNode saved = JSON.readTree(log.resolve("slice.json").toFile());
      CtSupport.EntryRange range =
          new CtSupport.EntryRange(
              saved.path("first_entry").longValue(), saved.path("end_entry").longValue());
      List<Path> files = SliceFetcher.files(log, range.firstTile(), range.endTile());
      for (Path file : files) {
        if (!Files.exists(file)) {
          throw new Args.UsageException("the download of " + log + " is not complete");
        }
      }
      slices.add(
          new Slice(
              saved.path("log").asText(),
              files,
              Instant.parse(saved.path("from").asText()).toEpochMilli(),
              Instant.parse(saved.path("to").asText()).toEpochMilli()));
    }
    if (slices.isEmpty()) {
      throw new Args.UsageException("no slice in " + dir);
    }
    return slices;
  }

  private static void print(
      Outcome o,
      BrandIndex index,
      Map<RankWeight, VariantChoice.Hits> hits,
      RankWeight chosen,
      PrintStream out) {
    out.println("entries\t" + o.entries());
    out.println("names\t" + o.names() + "\trejected\t" + o.rejectedNames());
    out.println("names whose search was cut short\t" + o.searchesCutShort());
    Map<MatchClass, Integer> byClass = new EnumMap<>(MatchClass.class);
    o.suppressed().values().forEach(cs -> cs.forEach(c -> byClass.merge(c, 1, Integer::sum)));
    long all =
        o.suppressed().values().stream()
            .filter(c -> c.size() == MatchClass.values().length)
            .count();
    out.println(
        "suppressed\t%s\tbrands %d\tin every class %d"
            .formatted(byClass, o.suppressed().size(), all));
    o.variants()
        .forEach((w, v) -> {
          out.println("== " + w);
          for (Tuner.AlertsPerDay s : v.steps()) {
            out.printf(
                Locale.ROOT,
                "alerts/day after %s\t%,d\tapprox %.1f%%\t%s\t%s%n",
                s.after(),
                s.total(),
                100 * s.approxShare(),
                s.both(),
                s.perLog());
          }
          out.println("ordinary words\t" + v.ordinaryWords().size() + "\t" + v.ordinaryWords());
          out.println("approxMinBrandLength\t" + v.approxMinBrandLength());
          for (Tuner.FloorRow f : v.floors()) {
            out.printf(
                Locale.ROOT,
                "floor %.2f%s\trows/day %s\tdomains in the slice %s%n",
                f.floor(),
                f.floor() == v.scoreFloor() ? " (chosen)" : "",
                f.rowsPerDay(),
                f.domainsInSlice());
          }
          Set<Integer> brands = new HashSet<>();
          v.domains().stream()
              .limit(VariantChoice.DOMAINS)
              .forEach(d -> brands.add(d.requireMatch().brandId()));
          out.println(
              "first %d domains\tdifferent brands %d\tpositives %s"
                  .formatted(VariantChoice.DOMAINS, brands.size(), hits.get(w)));
          for (int i = 0; i < Math.min(50, v.domains().size()); i++) {
            AlertCandidate d = v.domains().get(i);
            out.printf(
                Locale.ROOT,
                "%d\t%.3f\t%s\t%s%n",
                i + 1,
                d.score(),
                index.watchlist().brands().get(d.requireMatch().brandId()).label(),
                d.registrable());
          }
        });
    out.println("rank weight\t" + chosen + (hits.isEmpty() ? " (not compared)" : " (chosen)"));
  }

  private static Map<String, Object> document(
      Outcome o,
      RunInfo run,
      List<Slice> slices,
      BrandIndex index,
      RankWeight chosen,
      String scorerSha) {
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("kind", "tuning");
    doc.put("run_id", run.runId());
    doc.put("env", run.env());
    doc.put("git_sha", run.gitSha());
    doc.put("from", Instant.ofEpochMilli(slices.getFirst().fromMillis()).toString());
    doc.put("to", Instant.ofEpochMilli(slices.getFirst().toMillis()).toString());
    doc.put("watchlist_sha256", HexFormat.of().formatHex(index.watchlist().sha256()));
    doc.put("scorer_sha256_at_end", scorerSha);
    doc.put("slices_per_day", o.slicesPerDay());
    doc.put("entries", o.entries());
    doc.put("names", o.names());
    doc.put("rejected_names", o.rejectedNames());
    doc.put("searches_cut_short", o.searchesCutShort());
    doc.put("rank_weight", chosen);
    doc.put("suppressed", ScorerConfig.suppressedLines(o.suppressed()));
    Map<RankWeight, Object> variants = new EnumMap<>(RankWeight.class);
    o.variants()
        .forEach((w, v) -> {
          Map<String, Object> one = new LinkedHashMap<>();
          one.put("alerts_per_day_after_each_rule", v.steps());
          one.put("ordinary_words", v.ordinaryWords());
          one.put("approx_min_brand_length", v.approxMinBrandLength());
          one.put("score_floor", v.scoreFloor());
          one.put("floors", v.floors());
          one.put("tokens", v.tokens());
          variants.put(w, one);
        });
    doc.put("variants", variants);
    doc.put("classes", o.classes());
    return doc;
  }

  private static void writeCsv(Path file, List<AlertCandidate> alerts, BrandIndex index)
      throws IOException {
    List<String> lines = new ArrayList<>();
    lines.add(
        "place,score,registrable,name,brand,brand_rank,type,distance,matched_text,log,entry,ct_time");
    for (AlertCandidate a : alerts) {
      Brand b = index.watchlist().brands().get(a.requireMatch().brandId());
      // No field can hold a comma: names, labels and matched texts are normalized.
      lines.add(
          String.join(
              ",",
              Integer.toString(lines.size()),
              String.format(Locale.ROOT, "%.3f", a.score()),
              a.registrable(),
              a.name(),
              b.label(),
              Integer.toString(b.trancoRank()),
              a.requireMatch().type().name(),
              Integer.toString(a.requireMatch().distance()),
              a.skeleton().substring(a.spanStart(), a.spanEnd()),
              a.log(),
              Long.toString(a.entryIndex()),
              Instant.ofEpochMilli(a.ctTimeMillis()).toString()));
    }
    Files.write(file, lines);
  }

  /** Changes only the results of tuning in the JSON file, and the two lists it names. */
  private static void writeConfig(
      Path json, RankWeight rankWeight, Map<String, Set<MatchClass>> suppressed, Variant v)
      throws IOException {
    String text = Files.readString(json);
    JsonNode root = JSON.readTree(text);
    writeWords(
        json.resolveSibling(root.path("stopwordsFile").asText()),
        ScorerConfig.suppressedLines(suppressed));
    writeWords(json.resolveSibling(root.path("ordinaryWordsFile").asText()), v.ordinaryWords());
    Files.writeString(
        json,
        text.replaceFirst("(\"rankWeight\":\\s*)\"V[0-9]\"", "$1\"" + rankWeight + "\"")
            .replaceFirst("(\"approxMinBrandLength\":\\s*)[0-9]+", "$1" + v.approxMinBrandLength())
            .replaceFirst("(\"scoreFloor\":\\s*)[0-9.]+", "$1" + v.scoreFloor()));
  }

  private static void writeWords(Path file, Collection<String> words) throws IOException {
    Files.writeString(file, words.isEmpty() ? "" : String.join("\n", words) + "\n");
  }
}
