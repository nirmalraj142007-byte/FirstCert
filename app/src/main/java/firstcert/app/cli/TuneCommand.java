package firstcert.app.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import firstcert.app.config.Config;
import firstcert.app.eval.SliceFetcher;
import firstcert.app.eval.Tuner;
import firstcert.app.eval.Tuner.Outcome;
import firstcert.app.eval.Tuner.Slice;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.results.RunInfo;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.ScorerConfig;
import firstcert.core.watchlist.Brand;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * {@code tune}: applies the tuning rules to the downloaded slice, prints every number they use and
 * writes them to {@code results/raw/tuning/<run_id>.json}, and the best alerts to {@code
 * build/tuning/top200.csv} and {@code top200_domains.csv} (one alert per registrable domain). Only
 * with {@code --write-config} the result goes into the configuration files.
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
    Path scorer = Path.of(a.get("scorer", JobSupport.DEFAULT_SCORER));
    // Before the configuration changes, or the commit would count as dirty.
    RunInfo run = RunInfo.create(Config.fromEnv(System.getenv()));
    try {
      List<Slice> slices = slices(Path.of(a.get("slice", "build/tuning/slice")));
      BrandIndex index = MatchCommand.index(a);
      Outcome o = new Tuner(index, ScorerConfig.load(scorer), slices, threads).tune();
      print(o, out);

      Path csvDir = Path.of(a.get("csv-out", "build/tuning"));
      Files.createDirectories(csvDir);
      List<AlertCandidate> top = o.top();
      writeCsv(csvDir.resolve("top200.csv"), top.stream().limit(TOP).toList(), index);
      Set<String> domains = new HashSet<>();
      writeCsv(
          csvDir.resolve("top200_domains.csv"),
          top.stream().filter(t -> domains.add(t.registrable())).limit(TOP).toList(),
          index);

      if (a.flag("write-config")) {
        writeConfig(scorer, o);
      }
      Path results = Path.of(a.get("out", "results/raw/tuning")).resolve(run.runId() + ".json");
      Files.createDirectories(results.getParent());
      JSON.writeValue(
          results.toFile(), document(o, run, slices, index, ScorerConfig.load(scorer).sha256()));
      out.println("results\t" + results);
    } catch (IOException e) {
      throw new UncheckedIOException("tuning failed", e);
    }
  }

  /** Every log directory with a complete download. */
  private static List<Slice> slices(Path dir) throws IOException {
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

  private static void print(Outcome o, PrintStream out) {
    out.println("entries\t" + o.entries());
    out.println("names\t" + o.names() + "\trejected\t" + o.rejectedNames());
    out.println("names whose search was cut short\t" + o.searchesCutShort());
    for (Tuner.AlertsPerDay s : o.steps()) {
      out.printf(
          Locale.ROOT,
          "alerts/day after %s\t%,d\tapprox %.1f%%\t%s\t%s%n",
          s.after(),
          s.total(),
          100 * s.approxShare(),
          s.both(),
          s.perLog());
    }
    out.println("stopword brands\t" + o.stopwords().size() + "\t" + o.stopwords());
    out.println("ordinary words\t" + o.ordinaryWords().size() + "\t" + o.ordinaryWords());
    out.println("approxMinBrandLength\t" + o.approxMinBrandLength());
    for (Tuner.FloorRow f : o.floors()) {
      out.printf(
          Locale.ROOT,
          "floor %.2f%s\trows/day %s\tdomains in the slice %s%n",
          f.floor(),
          f.floor() == o.scoreFloor() ? " (chosen)" : "",
          f.rowsPerDay(),
          f.domainsInSlice());
    }
  }

  private static Map<String, Object> document(
      Outcome o, RunInfo run, List<Slice> slices, BrandIndex index, String scorerSha) {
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
    doc.put("alerts_per_day_after_each_rule", o.steps());
    doc.put("stopwords", o.stopwords());
    doc.put("ordinary_words", o.ordinaryWords());
    doc.put("approx_min_brand_length", o.approxMinBrandLength());
    doc.put("score_floor", o.scoreFloor());
    doc.put("floors", o.floors());
    doc.put("brands", o.brands());
    doc.put("tokens", o.tokens());
    return doc;
  }

  private static void writeCsv(Path file, List<AlertCandidate> alerts, BrandIndex index)
      throws IOException {
    List<String> lines = new ArrayList<>();
    lines.add(
        "place,score,registrable,name,brand,brand_rank,type,distance,matched_text,log,entry,ct_time");
    for (AlertCandidate a : alerts) {
      Brand b = index.watchlist().brands().get(a.match().brandId());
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
              a.match().type().name(),
              Integer.toString(a.match().distance()),
              a.skeleton().substring(a.spanStart(), a.spanEnd()),
              a.log(),
              Long.toString(a.entryIndex()),
              Instant.ofEpochMilli(a.ctTimeMillis()).toString()));
    }
    Files.write(file, lines);
  }

  /** Changes only the two numbers in the JSON file and the two word lists it names. */
  private static void writeConfig(Path json, Outcome o) throws IOException {
    String text = Files.readString(json);
    JsonNode root = JSON.readTree(text);
    writeWords(json.resolveSibling(root.path("stopwordsFile").asText()), o.stopwords());
    writeWords(json.resolveSibling(root.path("ordinaryWordsFile").asText()), o.ordinaryWords());
    Files.writeString(
        json,
        text.replaceFirst("(\"approxMinBrandLength\":\\s*)[0-9]+", "$1" + o.approxMinBrandLength())
            .replaceFirst("(\"scoreFloor\":\\s*)[0-9.]+", "$1" + o.scoreFloor()));
  }

  private static void writeWords(Path file, Collection<String> words) throws IOException {
    Files.writeString(file, words.stream().map(w -> w + "\n").reduce("", String::concat));
  }
}
