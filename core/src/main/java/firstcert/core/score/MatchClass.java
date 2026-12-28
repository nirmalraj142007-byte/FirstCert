package firstcert.core.score;

/** What rule 1 of tuning counts and suppresses separately for each brand. */
public enum MatchClass {
  /**
   * An EXACT match without a letter next to it, or only letters of a touching keyword: the
   * inside-word factor does not apply.
   */
  EXACT_WORD,
  /** An EXACT match to which the inside-word factor applies. */
  EXACT_INSIDE,
  TYPO,
  APPROX
}
