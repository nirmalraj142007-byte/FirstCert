package firstcert.app.fixtures;

import java.time.Duration;

/**
 * What a {@link FixtureServer} does wrong on purpose, with every file of a log.
 *
 * @param failRate the share of requests answered with 503 and {@code Retry-After: 1}, 0 to 1
 * @param latency how long every answer takes at least, also a refusal
 * @param outageAfter when the outage begins, counted from the first request for a data tile
 * @param outageFor how long every request is then answered with 503; zero for no outage
 * @param seed gives the same sequence of failures again; which request gets which depends on the
 *     order in which they arrive
 */
public record Faults(
    double failRate, Duration latency, Duration outageAfter, Duration outageFor, long seed) {
  public static final Faults NONE = new Faults(0, Duration.ZERO, Duration.ZERO, Duration.ZERO, 0);

  public Faults {
    if (!(failRate >= 0 && failRate <= 1)) {
      throw new IllegalArgumentException("the fail rate must be in [0, 1], got " + failRate);
    }
    if (latency.isNegative() || outageAfter.isNegative() || outageFor.isNegative()) {
      throw new IllegalArgumentException("times must not be negative");
    }
  }
}
