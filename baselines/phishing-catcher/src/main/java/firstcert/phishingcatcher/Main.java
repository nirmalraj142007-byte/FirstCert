// SPDX-License-Identifier: GPL-3.0-only
package firstcert.phishingcatcher;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Scores a file of names in a process of its own, so that no other module needs this one:
 *
 * <pre>
 * phishing-catcher &lt;names.tsv&gt; &lt;out.tsv&gt; &lt;lowest score&gt; [&lt;words.txt&gt; &lt;points&gt;]
 * </pre>
 *
 * <p>Each line of the names file is a registrable domain, a tab and a name in lowercase. Each line
 * of the result is a domain, a tab and the best score of its names. Domains below the lowest score
 * are left out. The words are more keywords, one a line; those the original has keep its points.
 */
public final class Main {
  private Main() {}

  public static void main(String[] args) throws IOException {
    if (args.length != 3 && args.length != 5) {
      System.err.println(
          "usage: phishing-catcher <names.tsv> <out.tsv> <lowest score> [<words.txt> <points>]");
      System.exit(2);
    }
    Map<String, Integer> words = new HashMap<>();
    if (args.length == 5) {
      int points = Integer.parseInt(args[4]);
      Files.readAllLines(Path.of(args[3])).forEach(w -> words.put(w, points));
    }
    PhishingCatcherScorer scorer = new PhishingCatcherScorer(words);
    int lowest = Integer.parseInt(args[2]);
    try (Stream<String> names = Files.lines(Path.of(args[0]));
        PrintStream out =
            new PrintStream(
                Files.newOutputStream(Path.of(args[1])), false, StandardCharsets.UTF_8)) {
      best(names, scorer, lowest).forEach((domain, score) -> out.println(domain + "\t" + score));
      if (out.checkError()) {
        throw new IOException("cannot write " + args[1]);
      }
    }
  }

  /** The best score of each domain that reaches the lowest one. */
  static Map<String, Integer> best(Stream<String> lines, PhishingCatcherScorer scorer, int lowest) {
    return new TreeMap<>(
        lines
            .parallel()
            .map(line -> List.of(line.split("\t", -1)))
            .map(line -> Map.entry(line.get(0), scorer.score(line.get(1))))
            .filter(e -> e.getValue() >= lowest)
            .collect(
                Collectors.toConcurrentMap(Map.Entry::getKey, Map.Entry::getValue, Math::max)));
  }
}
