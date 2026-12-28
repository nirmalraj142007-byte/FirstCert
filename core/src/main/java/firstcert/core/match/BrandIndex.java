package firstcert.core.match;

import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/** Finds the brands that a certificate name imitates. Thread-safe. */
public final class BrandIndex {
  /**
   * Table lookups per name, for all kinds of matches together; bounds the work an attacker can
   * cause with one long name.
   */
  static final int MAX_PROBES = 4_096;

  private final Watchlist watchlist;
  private final ContainmentIndex containment;
  private final DeleteKeyIndex deleteKeys;
  private final TrancoFilter tranco;
  private final LongAdder probeOverflows = new LongAdder();

  BrandIndex(
      Watchlist watchlist,
      ContainmentIndex containment,
      DeleteKeyIndex deleteKeys,
      TrancoFilter tranco) {
    this.watchlist = watchlist;
    this.containment = containment;
    this.deleteKeys = deleteKeys;
    this.tranco = tranco;
  }

  /**
   * Builds the index with a fresh random hash base and two fresh random 128-bit SipHash keys, one
   * for the delete-keys and one for the Tranco fingerprints.
   *
   * @param list the Tranco list file the watchlist was built from
   * @throws firstcert.core.watchlist.WatchlistException if it is another file
   */
  public static BrandIndex build(Watchlist w, TrancoList list) {
    list.requireListOf(w);
    SecureRandom random = new SecureRandom();
    BrandBytes brands = BrandBytes.of(w);
    return new BrandIndex(
        w,
        ContainmentIndex.build(brands, random.nextLong() | 1),
        DeleteKeyIndex.build(brands, random.nextLong(), random.nextLong()),
        TrancoFilter.build(list, random.nextLong(), random.nextLong()));
  }

  public Watchlist watchlist() {
    return watchlist;
  }

  ContainmentIndex containment() {
    return containment;
  }

  DeleteKeyIndex deleteKeys() {
    return deleteKeys;
  }

  /** Holds the secret key, for {@link IndexFile} only. */
  TrancoFilter tranco() {
    return tranco;
  }

  /** Whether a registrable domain (lowercase punycode) is on the Tranco list. */
  public boolean isTrancoDomain(String registrable) {
    return tranco.contains(registrable);
  }

  /**
   * The brands that a name imitates, or nothing if the name belongs to a domain on the Tranco list:
   *
   * <ul>
   *   <li>EXACT: every brand inside the skeleton labels left of the public suffix.
   *   <li>TYPO: every brand 1 to k edits away from a token of the registrable skeleton label, and
   *       not inside that token. The tokens are the whole label and its parts between hyphens, if
   *       they have 5 to 26 characters. k is 1 for brands shorter than 10 characters, otherwise 2.
   *   <li>APPROX: every brand of 6 to 24 characters that is one edit away from a part of a skeleton
   *       label left of the public suffix, unless it is EXACT or TYPO in that label; once per brand
   *       and label. The part is shorter than the label. It is as long as the brand if possible,
   *       else one longer, else one shorter, and then the leftmost.
   * </ul>
   *
   * <p>EXACT and TYPO are searched in all labels before APPROX, which needs the most lookups, so
   * that it never costs one of their matches. Each of the two rounds begins with the registrable
   * label and goes on from right to left, so padding with subdomains cannot hide an EXACT or TYPO
   * match in the registrable label behind the probe cap.
   */
  public List<Match> match(NormalizedName n) {
    return match(n, true, true);
  }

  /** Only the EXACT matches of {@link #match(NormalizedName)}, for comparison with baselines. */
  public List<Match> matchExact(NormalizedName n) {
    return match(n, false, false);
  }

  /** {@link #match(NormalizedName)} without APPROX, to measure what that costs. */
  public List<Match> matchExactAndTypo(NormalizedName n) {
    return match(n, true, false);
  }

  private List<Match> match(NormalizedName n, boolean typos, boolean approx) {
    if (isTrancoDomain(n.registrable())) {
      return List.of();
    }
    List<Match> matches = new ArrayList<>();
    MatchSink sink =
        (brandId, labelIndex, start, end, type, distance) ->
            matches.add(new Match(brandId, labelIndex, start, end, type, distance));
    // The skeleton has the same labels as the ASCII form, so the suffix starts at the same label.
    String[] labels = n.skeleton().split("\\.", -1);
    byte[][] bytes = new byte[n.subdomainLabels().size() + 1][];
    ProbeBudget budget = new ProbeBudget(MAX_PROBES);
    int registrable = n.subdomainLabels().size();
    for (int i = registrable; i >= 0 && !budget.exceeded(); i--) {
      byte[] label = labels[i].getBytes(StandardCharsets.US_ASCII);
      bytes[i] = label;
      containment.find(label, i, sink, budget.remaining());
      if (budget.take(containment.probes(label.length)) && typos && i == registrable) {
        findTypos(label, i, sink, budget);
      }
    }
    if (approx) {
      int better = matches.size();
      MatchSink rest =
          (brandId, labelIndex, start, end, type, distance) -> {
            if (!contains(matches, better, brandId, labelIndex)) {
              sink.accept(brandId, labelIndex, start, end, type, distance);
            }
          };
      for (int i = registrable; i >= 0 && !budget.exceeded(); i--) {
        deleteKeys.findApprox(bytes[i], i, rest, budget);
      }
    }
    if (budget.exceeded()) {
      probeOverflows.increment();
    }
    return List.copyOf(matches);
  }

  /** Whether one of the first {@code count} matches is of this brand in this label. */
  private static boolean contains(List<Match> matches, int count, int brandId, int labelIndex) {
    for (int i = 0; i < count; i++) {
      Match m = matches.get(i);
      if (m.brandId() == brandId && m.labelIndex() == labelIndex) {
        return true;
      }
    }
    return false;
  }

  /** Searches the whole label and, if it has hyphens, the parts between them. */
  private void findTypos(byte[] label, int labelIndex, MatchSink sink, ProbeBudget budget) {
    findTypos(label, 0, label.length, labelIndex, sink, budget);
    int start = 0;
    for (int i = 0; i <= label.length; i++) {
      if (i == label.length ? start > 0 : label[i] == '-') {
        findTypos(label, start, i, labelIndex, sink, budget);
        start = i + 1;
      }
    }
  }

  private void findTypos(
      byte[] label, int start, int end, int labelIndex, MatchSink sink, ProbeBudget budget) {
    int length = end - start;
    if (length >= DeleteKeyIndex.MIN_TOKEN
        && length <= DeleteKeyIndex.MAX_TOKEN
        && !budget.exceeded()) {
      byte[] token = Arrays.copyOfRange(label, start, end);
      deleteKeys.findTypos(token, labelIndex, start, sink, budget);
    }
  }

  /**
   * Size of the index. The bytes are those of the arrays; the {@link Watchlist} object is extra.
   *
   * @param deleteKeys number of distinct delete-keys
   * @param sharedDeleteKeys how many of them several brands give
   * @param tableCapacity slots of the delete-key table
   * @param containmentBytes brand labels and containment table
   * @param deleteTableBytes the delete-key table
   * @param deletePostingBytes the brands of shared delete-keys
   * @param trancoBytes the Tranco fingerprints
   */
  public record Stats(
      int deleteKeys,
      int sharedDeleteKeys,
      int tableCapacity,
      long containmentBytes,
      long deleteTableBytes,
      long deletePostingBytes,
      long trancoBytes) {

    /** Share of the slots of the delete-key table in use. */
    public double loadFactor() {
      return (double) deleteKeys / tableCapacity;
    }

    public long totalBytes() {
      return containmentBytes + deleteTableBytes + deletePostingBytes + trancoBytes;
    }
  }

  public Stats stats() {
    DeleteKeyIndex d = deleteKeys;
    ContainmentIndex c = containment;
    return new Stats(
        d.keys(),
        d.sharedKeys(),
        d.table.length,
        c.brandBytes.length
            + 4L * (c.brandOffset.length + c.brandLength.length + c.distinctLengths.length)
            + 8L * c.table.length,
        8L * d.table.length,
        4L * (d.postingStart.length + d.postings.length),
        8L * tranco.fingerprints.length);
  }

  /** Names whose search stopped at the probe cap, so that a match may have been missed. */
  public long probeOverflows() {
    return probeOverflows.sum();
  }
}
