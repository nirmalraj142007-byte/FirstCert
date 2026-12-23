package firstcert.core.match;

/** Receives matches as plain values, so that a search allocates nothing. */
@FunctionalInterface
public interface MatchSink {
  /** Called once per match; the arguments are the components of {@link Match}. */
  void accept(int brandId, int labelIndex, int start, int end, MatchType type, int distance);
}
