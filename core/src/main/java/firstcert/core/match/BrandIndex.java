package firstcert.core.match;

import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.TrancoList;
import firstcert.core.watchlist.Watchlist;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/** Finds the brands that a certificate name imitates. Thread-safe. */
public final class BrandIndex {
  /** Table lookups per name; bounds the work an attacker can cause with one long name. */
  static final int MAX_PROBES = 4_096;

  private final Watchlist watchlist;
  private final ContainmentIndex containment;
  private final TrancoFilter tranco;
  private final LongAdder probeCapOverflows = new LongAdder();

  BrandIndex(Watchlist watchlist, ContainmentIndex containment, TrancoFilter tranco) {
    this.watchlist = watchlist;
    this.containment = containment;
    this.tranco = tranco;
  }

  /**
   * Builds the index with a fresh random hash base and a fresh random 128-bit fingerprint key.
   *
   * @param list the Tranco list file the watchlist was built from
   * @throws firstcert.core.watchlist.WatchlistException if it is another file
   */
  public static BrandIndex build(Watchlist w, TrancoList list) {
    list.requireListOf(w);
    SecureRandom random = new SecureRandom();
    return new BrandIndex(
        w,
        ContainmentIndex.build(w, random.nextLong() | 1),
        TrancoFilter.build(list, random.nextLong(), random.nextLong()));
  }

  public Watchlist watchlist() {
    return watchlist;
  }

  ContainmentIndex containment() {
    return containment;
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
   * The brands inside the skeleton labels left of the public suffix, or nothing if the name belongs
   * to a domain on the Tranco list. The registrable label is searched first, then the subdomain
   * labels from right to left, so padding with subdomains cannot hide a brand in the registrable
   * label behind the probe cap.
   */
  public List<Match> match(NormalizedName n) {
    if (isTrancoDomain(n.registrable())) {
      return List.of();
    }
    List<Match> matches = new ArrayList<>();
    MatchSink sink =
        (brandId, labelIndex, start, end, type, distance) ->
            matches.add(new Match(brandId, labelIndex, start, end, type, distance));
    // The skeleton has the same labels as the ASCII form, so the suffix starts at the same label.
    String[] labels = n.skeleton().split("\\.", -1);
    long budget = MAX_PROBES;
    for (int i = n.subdomainLabels().size(); i >= 0; i--) {
      byte[] label = labels[i].getBytes(StandardCharsets.US_ASCII);
      containment.find(label, i, sink, budget);
      budget -= containment.probes(label.length);
      if (budget < 0) {
        probeCapOverflows.increment();
        break;
      }
    }
    return List.copyOf(matches);
  }

  /** Names whose search stopped at the probe cap, so that a match may have been missed. */
  public long probeCapOverflows() {
    return probeCapOverflows.sum();
  }
}
