package firstcert.core.score;

/**
 * What {@link WeightScorer} knows about a match. Digits, hyphens and length are those of the label
 * that holds the match.
 *
 * @param suffix the public suffix of the name
 * @param keyword the name has a keyword besides the match
 * @param suppressed the class is suppressed for the brand, so the match scores 0
 */
public record MatchFeatures(
    int brandId,
    MatchClass matchClass,
    Place place,
    String suffix,
    boolean keyword,
    int digits,
    int hyphens,
    int length,
    boolean suppressed) {

  /** Where the brand is. */
  public enum Place {
    /** It is the whole registrable label. */
    WHOLE,
    /** It is a part of the registrable label. */
    PART,
    SUBDOMAIN
  }
}
