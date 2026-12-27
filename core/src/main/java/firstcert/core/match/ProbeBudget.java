package firstcert.core.match;

/** The table lookups one name may still cost. Not thread-safe. */
final class ProbeBudget {
  private long remaining;

  ProbeBudget(long probes) {
    this.remaining = probes;
  }

  /** Lookups left; negative once a search needed more than there were. */
  long remaining() {
    return remaining;
  }

  /** Takes {@code probes} lookups; false if there were not that many. */
  boolean take(long probes) {
    remaining -= probes;
    return remaining >= 0;
  }

  /** Whether a search was cut short, so that a match may be missing. */
  boolean exceeded() {
    return remaining < 0;
  }
}
