package firstcert.core.match;

import firstcert.core.normalize.NormalizedName;
import firstcert.core.watchlist.Watchlist;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/** Finds the brands that a certificate name imitates. Thread-safe. */
public final class BrandIndex {
  /** Table lookups per name; bounds the work an attacker can cause with one long name. */
  static final int MAX_PROBES = 4_096;

  private final Watchlist watchlist;
  private final ContainmentIndex containment;
  private final long[] trancoFingerprints;
  private final LongAdder probeCapOverflows = new LongAdder();

  BrandIndex(Watchlist watchlist, ContainmentIndex containment) {
    this.watchlist = watchlist;
    this.containment = containment;
    this.trancoFingerprints = watchlist.trancoRegistrableFingerprints();
  }

  /** Builds the index with a fresh random hash base. */
  public static BrandIndex build(Watchlist w) {
    return new BrandIndex(w, ContainmentIndex.build(w, new SecureRandom().nextLong() | 1));
  }

  public Watchlist watchlist() {
    return watchlist;
  }

  ContainmentIndex containment() {
    return containment;
  }

  /** Whether a registrable domain (lowercase punycode) is on the Tranco list. */
  public boolean isTrancoDomain(String registrable) {
    return Arrays.binarySearch(trancoFingerprints, Watchlist.fingerprint(registrable)) >= 0;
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
