package firstcert.core.match;

/** How a name resembles a brand. */
public enum MatchType {
  /** The brand appears unchanged inside a label. */
  EXACT,
  /** A token of the registrable label is one or two typing errors away from the brand. */
  TYPO,
  /** Within a small edit distance of the brand. */
  APPROX
}
