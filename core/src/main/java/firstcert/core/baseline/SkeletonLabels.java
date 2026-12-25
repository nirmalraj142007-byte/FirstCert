package firstcert.core.baseline;

import firstcert.core.normalize.NormalizedName;
import java.util.Arrays;

/** The labels the brand index searches, so that the baselines do the same work. */
final class SkeletonLabels {
  private SkeletonLabels() {}

  /**
   * The skeleton labels left of the public suffix, leftmost first; the last one is the registrable
   * label.
   */
  static String[] of(NormalizedName n) {
    // The skeleton has the same labels as the ASCII form, so the suffix starts at the same label.
    return Arrays.copyOf(n.skeleton().split("\\.", -1), n.subdomainLabels().size() + 1);
  }
}
