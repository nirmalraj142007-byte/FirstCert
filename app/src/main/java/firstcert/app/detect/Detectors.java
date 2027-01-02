package firstcert.app.detect;

import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.core.normalize.NormalizedName;
import firstcert.phishingcatcher.PhishingCatcherScorer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * FirstCert and the tools it is compared with. Each one keeps its own scores and gets its best
 * honest chance (docs/eval_rules.md); none of the others knows the Tranco list, as in the
 * originals. All of them are thread-safe.
 */
public final class Detectors {
  private Detectors() {}

  /** One way to find suspicious names. */
  public interface Detector {
    /** {@code alerts.detector}: never change one. */
    short id();

    /** Alerts with a lower score are not stored. */
    double floor();

    /** What it reports about the names of one certificate; nothing below the floor is needed. */
    List<AlertCandidate> evaluate(EntryContext entry);
  }

  /**
   * One log entry.
   *
   * @param names the different names that can be matched
   * @param letsEncrypt whether Let's Encrypt has issued the certificate
   */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  public record EntryContext(
      String log,
      long entryIndex,
      byte[] leafHash,
      long ctTimeMillis,
      List<NormalizedName> names,
      boolean letsEncrypt) {
    private AlertCandidate alert(short detector, NormalizedName n, double score) {
      return new AlertCandidate(
          detector,
          log,
          entryIndex,
          leafHash,
          ctTimeMillis,
          n.ascii(),
          n.skeleton(),
          n.registrable(),
          null,
          score);
    }
  }

  /** The index with the frozen scorer, also for names without a brand. */
  public record FirstCert(CertificateMatcher matcher) implements Detector {
    public static final short ID = 0;

    @Override
    public short id() {
      return ID;
    }

    @Override
    public double floor() {
      return matcher.scoreFloor();
    }

    /** Every match, also below the floor. */
    @Override
    public List<AlertCandidate> evaluate(EntryContext e) {
      return matcher.rate(e.log(), e.entryIndex(), e.leafHash(), e.ctTimeMillis(), e.names());
    }
  }

  /** phishing_catcher, and the same with the list of phished brands as more keywords. */
  public static final class PhishingCatcher implements Detector {
    public static final short ID = 1;
    public static final short TOP500_ID = 2;

    /** The lowest score that the original reports. */
    private static final int LOWEST = 65;

    /** What the original adds outside its scoring function for a certificate of Let's Encrypt. */
    private static final int LETS_ENCRYPT = 10;

    /** What a strong keyword has in the original, which then also looks for typos of it. */
    private static final int TOP500_POINTS = 70;

    private final short id;
    private final int floor;
    private final ToIntFunction<String> scorer;

    private PhishingCatcher(short id, int floor, ToIntFunction<String> scorer) {
      this.id = id;
      this.floor = floor;
      this.scorer = scorer;
    }

    public static PhishingCatcher original(int floor) {
      return new PhishingCatcher(ID, floor, new PhishingCatcherScorer()::score);
    }

    /**
     * With at least 70 points for every name that contains one of the brands, and 70 for every word
     * of it that is one edit away from one. That holds for the brands the original has with fewer
     * points too; none loses points.
     *
     * @param brands one a line; lines with # are the header
     */
    public static PhishingCatcher withTop500(Path brands, int floor) {
      try (Stream<String> lines = Files.lines(brands)) {
        return new PhishingCatcher(
            TOP500_ID,
            floor,
            KeywordTable.scorer(
                lines.filter(l -> !l.isBlank() && !l.startsWith("#")).toList(), TOP500_POINTS));
      } catch (IOException e) {
        throw new UncheckedIOException("cannot read the brands " + brands, e);
      }
    }

    @Override
    public short id() {
      return id;
    }

    @Override
    public double floor() {
      return floor;
    }

    @Override
    public List<AlertCandidate> evaluate(EntryContext e) {
      List<AlertCandidate> out = new ArrayList<>();
      int more = e.letsEncrypt() ? LETS_ENCRYPT : 0;
      for (NormalizedName n : e.names()) {
        int score = scorer.applyAsInt(n.ascii()) + more;
        if (score >= floor) {
          out.add(e.alert(id, n, score));
        }
      }
      return out;
    }
  }

  /** Registrable domains that dnstwist lists for a brand, better known brands first. */
  public record Dnstwist(PermutationSet permutations) implements Detector {
    public static final short ID = 3;

    @Override
    public short id() {
      return ID;
    }

    @Override
    public double floor() {
      return 0;
    }

    @Override
    public List<AlertCandidate> evaluate(EntryContext e) {
      List<AlertCandidate> out = new ArrayList<>();
      Set<String> seen = new HashSet<>();
      for (NormalizedName n : e.names()) {
        int rank = seen.add(n.registrable()) ? permutations.rank(n.registrable()) : 0;
        if (rank > 0) {
          out.add(e.alert(ID, n, 1 + 1 / Math.log10(rank + 9)));
        }
      }
      return out;
    }
  }

  /**
   * All detectors, with the floors of amendment 6. What is below them is not stored, but it has no
   * place among the first 2,000 domains of a day either, which is checked for every day.
   */
  public static final String ALL = "firstcert,pc:100,pc_top500:120,dnstwist";

  /**
   * The detectors with these names, in this order. phishing_catcher needs the lowest score to store
   * after its name, as in {@code pc:100}; the others have a fixed one.
   *
   * @throws IllegalArgumentException if a name is unknown, repeated or has a wrong floor
   */
  public static List<Detector> of(
      String names, CertificateMatcher matcher, Path top500, Path dnstwist) {
    check(names);
    return Arrays.stream(names.split(",", -1))
        .map(n ->
            switch (name(n)) {
              case "firstcert" -> new FirstCert(matcher);
              case "pc" -> PhishingCatcher.original(floor(n));
              case "pc_top500" -> PhishingCatcher.withTop500(top500, floor(n));
              default -> new Dnstwist(PermutationSet.read(dnstwist));
            })
        .toList();
  }

  /** Whether {@link #of} accepts these names. */
  public static void check(String names) {
    Set<String> seen = new HashSet<>();
    for (String n : names.split(",", -1)) {
      boolean scored = name(n).equals("pc") || name(n).equals("pc_top500");
      if (!NAMES.containsKey(name(n))
          || !seen.add(name(n))
          || scored != FLOOR.matcher(n).find()
          || (scored && floor(n) < PhishingCatcher.LOWEST)
          || (!scored && n.contains(":"))) {
        throw new IllegalArgumentException(
            "detectors are firstcert, pc:<floor>, pc_top500:<floor> and dnstwist, with floors from "
                + PhishingCatcher.LOWEST
                + " on; got "
                + names);
      }
    }
  }

  private static final Pattern FLOOR = Pattern.compile(":[0-9]{2,3}$");

  private static String name(String withFloor) {
    return withFloor.replaceFirst(":.*", "");
  }

  private static int floor(String withFloor) {
    return Integer.parseInt(withFloor.substring(withFloor.indexOf(':') + 1));
  }

  public static final String FIRSTCERT = "firstcert";

  /** The name of a detector in {@link #NAMES}. */
  public static String nameOf(short id) {
    return NAMES.entrySet().stream()
        .filter(e -> e.getValue() == id)
        .map(Map.Entry::getKey)
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("no detector " + id));
  }

  /** The name of each detector in the API and on the command line. */
  public static final Map<String, Short> NAMES =
      Map.of(
          FIRSTCERT,
          FirstCert.ID,
          "pc",
          PhishingCatcher.ID,
          "pc_top500",
          PhishingCatcher.TOP500_ID,
          "dnstwist",
          Dnstwist.ID);
}
