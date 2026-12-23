package firstcert.core.match;

/** How a name resembles a brand. */
public enum MatchType {
  /** The brand appears unchanged inside a label. */
  EXACT,
  /** A listed typing or lookalike error of the brand. */
  TYPO,
  /** Within a small edit distance of the brand. */
  APPROX
}
