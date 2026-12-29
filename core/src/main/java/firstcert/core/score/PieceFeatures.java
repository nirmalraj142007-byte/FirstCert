package firstcert.core.score;

import firstcert.core.match.Match;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The hashed features of a name for scorer v3, the same for training and for scoring
 * (docs/DECISIONS.md, amendment 4): pieces of its labels, its public suffix, the shape of the
 * registrable label and its best brand match. Thread-safe.
 *
 * <p>A feature is 32 bits: {@link Kind} in the upper 3, a hash of its text in the lower 29.
 * Changing anything here makes the committed weights wrong.
 */
public final class PieceFeatures {
  static final int KIND_SHIFT = 29;

  private static final int SHORTEST = 3;
  private static final int LONGEST = 5;
  private static final char START = '^';
  private static final char END = '$';

  private static final int MAX_LENGTH = 40;
  private static final int MAX_DIGITS = 10;
  private static final int MAX_FEW = 5;

  /** The upper bits of a feature; {@code scripts/scorer_v3.py} has the same numbers. */
  enum Kind {
    PIECE(0),
    SUBDOMAIN_PIECE(1),
    SUBDOMAIN_LABEL(2),
    SUFFIX(3),
    SHAPE(4),
    SHAPE_AND_SUFFIX(5),
    BRAND(6);

    final int code;

    Kind(int code) {
      this.code = code;
    }
  }

  /**
   * The features of one name.
   *
   * @param features different ones, in ascending order
   * @param best the only match whose brand counts, or null
   */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  public record Name(int[] features, @Nullable Match best) {}

  private record Candidate(Match match, MatchFeatures features, Brand brand) {}

  private static final Comparator<Candidate> BEST_FIRST =
      Comparator.comparing((Candidate c) -> c.features().matchClass())
          .thenComparingInt(c -> c.match().distance())
          .thenComparing(c -> c.brand().label().length(), Comparator.reverseOrder())
          .thenComparingInt(c -> c.brand().trancoRank())
          .thenComparing(c -> c.match().labelIndex(), Comparator.reverseOrder())
          .thenComparingInt(c -> c.match().start())
          .thenComparingInt(c -> c.match().end());

  private final FeatureExtractor matches;
  private final Watchlist watchlist;

  PieceFeatures(FeatureExtractor matches, Watchlist watchlist) {
    this.matches = matches;
    this.watchlist = watchlist;
  }

  /** With the word lists of a v2 configuration, which are also those of v3, for training. */
  public static PieceFeatures forTraining(WeightConfig lists, Watchlist watchlist) {
    return new PieceFeatures(FeatureExtractor.of(lists, watchlist), watchlist);
  }

  /** The features of a name with all its matches. */
  public Name of(NormalizedName n, List<Match> found) {
    Collector out = new Collector();
    String[] labels = n.skeleton().split("\\.", -1);
    int registrable = n.subdomainLabels().size();
    for (int i = 0; i < registrable; i++) {
      if (!matches.isServiceLabel(labels[i])) {
        String label = digitsAsZero(labels[i]);
        pieces(Kind.SUBDOMAIN_PIECE, label, out);
        out.add(Kind.SUBDOMAIN_LABEL, label);
      }
    }
    String suffix = n.registrable().substring(n.registrableLabel().length() + 1);
    String label = digitsAsZero(labels[registrable]);
    pieces(Kind.PIECE, label, out);
    out.add(Kind.SUFFIX, suffix);
    shape(label, suffix, out);
    Candidate best = best(n, found);
    if (best != null) {
      MatchClass c = best.features().matchClass();
      boolean exact = c == MatchClass.EXACT_WORD || c == MatchClass.EXACT_INSIDE;
      out.add(Kind.BRAND, (exact ? "exact " : "near ") + best.brand().label());
      out.add(Kind.BRAND, "class " + c.name());
      out.add(Kind.BRAND, "place " + best.features().place().name());
      if (best.features().keyword()) {
        out.add(Kind.BRAND, "keyword");
      }
    }
    return new Name(out.distinct(), best == null ? null : best.match());
  }

  private @Nullable Candidate best(NormalizedName n, List<Match> found) {
    Candidate best = null;
    @Nullable MatchFeatures[] features = matches.of(n, found);
    for (int i = 0; i < features.length; i++) {
      MatchFeatures f = features[i];
      if (f == null || f.suppressed()) {
        continue;
      }
      Candidate c = new Candidate(found.get(i), f, watchlist.brands().get(found.get(i).brandId()));
      if (best == null || BEST_FIRST.compare(c, best) < 0) {
        best = c;
      }
    }
    return best;
  }

  /** All pieces of 3 to 5 characters of a label between a start and an end mark. */
  private static void pieces(Kind kind, String label, Collector out) {
    String marked = START + label + END;
    for (int from = 0; from + SHORTEST <= marked.length(); from++) {
      long hash = Collector.FNV_BASIS;
      int last = Math.min(from + LONGEST, marked.length());
      for (int i = from; i < last; i++) {
        hash = Collector.step(hash, marked.charAt(i));
        if (i - from + 1 >= SHORTEST) {
          out.add(kind, hash);
        }
      }
    }
  }

  private static void shape(String label, String suffix, Collector out) {
    int digits = 0;
    int hyphens = 0;
    int longest = 0;
    int[] byLength = new int[label.length() + 1];
    int part = 0;
    for (int i = 0; i <= label.length(); i++) {
      if (i == label.length() || label.charAt(i) == '-') {
        hyphens += i == label.length() ? 0 : 1;
        longest = Math.max(longest, part);
        byLength[part]++;
        part = 0;
      } else {
        digits += label.charAt(i) == '0' ? 1 : 0;
        part++;
      }
    }
    int equal = 0;
    for (int length = 1; length < byLength.length; length++) { // empty parts do not count
      equal = Math.max(equal, byLength[length]);
    }
    for (String step :
        List.of(
            "length " + Math.min(label.length(), MAX_LENGTH),
            "digits " + Math.min(digits, MAX_DIGITS),
            "hyphens " + Math.min(hyphens, MAX_FEW),
            "longest " + Math.min(longest, MAX_LENGTH),
            "equal " + Math.min(equal, MAX_FEW))) {
      out.add(Kind.SHAPE, step);
      out.add(Kind.SHAPE_AND_SUFFIX, step + " " + suffix);
    }
  }

  private static String digitsAsZero(String label) {
    char[] c = label.toCharArray();
    for (int i = 0; i < c.length; i++) {
      if (c[i] >= '0' && c[i] <= '9') {
        c[i] = '0';
      }
    }
    return new String(c);
  }

  /** The feature with a text, as {@link #of} gives it. */
  static int feature(Kind kind, String text) {
    long hash = Collector.FNV_BASIS;
    for (int i = 0; i < text.length(); i++) {
      hash = Collector.step(hash, text.charAt(i));
    }
    return Collector.feature(kind, hash);
  }

  private static final class Collector {
    static final long FNV_BASIS = 0xcbf29ce484222325L;

    private int[] values = new int[128];
    private int size;

    static long step(long hash, char c) {
      return (hash ^ c) * 0x100000001b3L;
    }

    /** The low bits of FNV-1a alone would depend on few characters. */
    static int feature(Kind kind, long hash) {
      long h = (hash ^ (hash >>> 32)) * 0xd6e8feb86659fd93L;
      h = (h ^ (h >>> 32)) * 0xd6e8feb86659fd93L;
      return kind.code << KIND_SHIFT | (int) (h >>> (64 - KIND_SHIFT));
    }

    void add(Kind kind, String text) {
      append(PieceFeatures.feature(kind, text));
    }

    void add(Kind kind, long hash) {
      append(feature(kind, hash));
    }

    private void append(int value) {
      if (size == values.length) {
        values = Arrays.copyOf(values, 2 * size);
      }
      values[size++] = value;
    }

    int[] distinct() {
      Arrays.sort(values, 0, size);
      int kept = 0;
      for (int i = 0; i < size; i++) {
        if (i == 0 || values[i] != values[i - 1]) {
          values[kept++] = values[i];
        }
      }
      return Arrays.copyOf(values, kept);
    }
  }
}
