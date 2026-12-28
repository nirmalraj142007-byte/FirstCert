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
   * Table lookups per name, containment and typos together; bounds the work an attacker can cause
   * with one long name.
   */
  static final int MAX_PROBES = 4_096;

  private final Watchlist watchlist;
  private final ContainmentIndex containment;
  private final DeleteKeyIndex deleteKeys;
  private final TrancoFilter tranco;
  private final LongAdder probeCapOverflows = new LongAdder();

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
   * </ul>
   *
   * <p>The registrable label is searched first, for both, then the subdomain labels from right to
   * left, so padding with subdomains cannot hide a brand in the registrable label behind the probe
   * cap.
   */
  public List<Match> match(NormalizedName n) {
    return match(n, true);
  }

  /** Only the EXACT matches of {@link #match(NormalizedName)}, for comparison with baselines. */
  public List<Match> matchExact(NormalizedName n) {
    return match(n, false);
  }

  private List<Match> match(NormalizedName n, boolean typos) {
    if (isTrancoDomain(n.registrable())) {
      return List.of();
    }
    List<Match> matches = new ArrayList<>();
    MatchSink sink =
        (brandId, labelIndex, start, end, type, distance) ->
            matches.add(new Match(brandId, labelIndex, start, end, type, distance));
    // The skeleton has the same labels as the ASCII form, so the suffix starts at the same label.
    String[] labels = n.skeleton().split("\\.", -1);
    ProbeBudget budget = new ProbeBudget(MAX_PROBES);
    int registrable = n.subdomainLabels().size();
    for (int i = registrable; i >= 0 && !budget.exceeded(); i--) {
      byte[] label = labels[i].getBytes(StandardCharsets.US_ASCII);
      containment.find(label, i, sink, budget.remaining());
      if (budget.take(containment.probes(label.length)) && typos && i == registrable) {
        findTypos(label, i, sink, budget);
      }
    }
    if (budget.exceeded()) {
      probeCapOverflows.increment();
    }
    return List.copyOf(matches);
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
  public long probeCapOverflows() {
    return probeCapOverflows.sum();
  }
}
