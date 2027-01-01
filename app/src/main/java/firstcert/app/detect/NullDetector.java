package firstcert.app.detect;

import com.google.common.hash.HashFunction;
import com.google.common.hash.Hashing;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Random;

/**
 * The null baseline of docs/eval_rules.md: a detector that knows nothing and gives its places of a
 * day to registrable domains in a random order. What it catches, chance catches.
 *
 * <p>K counts distinct registrable domains a day for every detector, so the random order is one of
 * domains, not of certificates, and a domain is among the first K of D with probability K / D. The
 * place comes from a hash of day and domain with a key from a fixed seed: no list of all domains of
 * a day is needed, every day has an order of its own, and a larger K only adds domains.
 *
 * <p>D is the number of domains in six hours of 10 December 2026, the larger of the two December
 * slices. A whole day has more, so K / D is too large and the baseline slightly too strong, never
 * too weak.
 */
public final class NullDetector {
  private static final long SEED = 20261219;

  private static final HashFunction HASH = hash(new Random(SEED));

  private static HashFunction hash(Random keys) {
    return Hashing.sipHash24(keys.nextLong(), keys.nextLong());
  }

  /** Which domains compete for the places. */
  public enum Domains {
    ALL(2_455_911),
    /** Without hosting, as FirstCert is ranked in the original measure. */
    OWN(2_059_824);

    private final int perDay;

    Domains(int perDay) {
      this.perDay = perDay;
    }

    /** Distinct registrable domains in both logs, 2026-12-10 00:00 to 06:00 UTC. */
    public int perDay() {
      return perDay;
    }
  }

  private NullDetector() {}

  /**
   * Whether the domain has one of the first {@code k} places of the day.
   *
   * @param registrable in lowercase punycode, with at least one certificate on that day; for {@link
   *     Domains#OWN} the caller leaves out hosting
   * @param k places a day: 500, 2,000, or one of them times the coverage c, so not always a whole
   *     number
   */
  public static boolean catches(LocalDate day, String registrable, Domains among, double k) {
    if (!(k > 0) || k > among.perDay()) {
      throw new IllegalArgumentException("K must be above 0 and at most " + among.perDay());
    }
    return position(day, registrable) < k / among.perDay();
  }

  /** The place of a domain in the order of a day, from 0 (first) to 1. */
  static double position(LocalDate day, String registrable) {
    long hash = HASH.hashString(day + " " + registrable, StandardCharsets.UTF_8).asLong();
    return (hash >>> 11) * 0x1p-53;
  }
}
