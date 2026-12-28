package firstcert.core.match;

/** How a name resembles a brand. */
public enum MatchType {
  /** The brand appears unchanged inside a label. */
  EXACT,
  /** A token of the registrable label is one or two typing errors away from the brand. */
  TYPO,
  /** A part of a label is one typing error away from a brand that is neither of the above there. */
  APPROX
}
