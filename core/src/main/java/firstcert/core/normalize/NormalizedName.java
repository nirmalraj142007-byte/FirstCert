package firstcert.core.normalize;

import java.util.List;

/**
 * A certificate name in matchable form.
 *
 * @param original the input, unchanged
 * @param ascii lowercase punycode form, without wildcard label or trailing dot
 * @param skeleton what the name looks like: ASCII characters kept, each non-ASCII character of the
 *     Unicode form replaced by its confusable skeleton without nonspacing marks, or {@code ?} when
 *     that is still not ASCII or contains a dot; always has as many labels as {@code ascii}
 * @param registrable the registrable domain (public suffix plus one label), in punycode
 * @param registrableLabel the first label of {@code registrable}
 * @param subdomainLabels the labels left of {@code registrable}
 * @param wildcard whether the input started with {@code *.}
 */
public record NormalizedName(
    String original,
    String ascii,
    String skeleton,
    String registrable,
    String registrableLabel,
    List<String> subdomainLabels,
    boolean wildcard) {
  public NormalizedName {
    subdomainLabels = List.copyOf(subdomainLabels);
  }
}
