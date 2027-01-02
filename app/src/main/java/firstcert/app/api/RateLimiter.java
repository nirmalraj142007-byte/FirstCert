package firstcert.app.api;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A token bucket for each client and kind of request. A client is the address of the connection,
 * never one from a header such as X-Forwarded-For, which everybody can write. An IPv6 client has a
 * whole /64 to choose addresses from, so that is one client.
 *
 * <p>Remembers a limited number of clients. The one that was quiet for the longest time is
 * forgotten first; after five seconds without a request its buckets are full again, like those of a
 * new client. Thread-safe.
 */
final class RateLimiter {
  /** Kinds of requests, which are counted apart. */
  enum Limit {
    /** Everything that is not named below. */
    NORMAL(20, 40),
    /** Two pages that ask once a second use all of it; the burst covers their irregular timing. */
    CLUSTER(2, 10);

    final int perSecond;
    final int burst;

    Limit(int perSecond, int burst) {
      this.perSecond = perSecond;
      this.burst = burst;
    }
  }

  static final int MAX_CLIENTS = 10_000;

  private static final double NANOS = 1e9;

  private record Key(Limit limit, String client) {}

  private record Bucket(double tokens, long atNanos) {}

  /** The first {@code bits} bits of an address. */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  private record Range(byte[] address, int bits) {
    boolean contains(byte[] other) {
      if (other.length != address.length) {
        return false;
      }
      for (int i = 0; i < bits; i++) {
        int mask = 0x80 >> (i % 8);
        if ((address[i / 8] & mask) != (other[i / 8] & mask)) {
          return false;
        }
      }
      return true;
    }
  }

  private static final Pattern CIDR = Pattern.compile("([0-9a-fA-F:.]+)/([0-9]{1,3})");

  private final List<Range> allowed;
  private final LongSupplier nanoTime;
  private final int maxBuckets;

  @GuardedBy("this")
  private final Map<Key, Bucket> buckets = new LinkedHashMap<>(16, 0.75f, true);

  /**
   * @param allowlist CIDR ranges separated by commas, whose addresses have no limit; may be empty
   * @throws IllegalArgumentException if it holds anything else
   */
  RateLimiter(String allowlist) {
    this(allowlist, System::nanoTime, MAX_CLIENTS);
  }

  RateLimiter(String allowlist, LongSupplier nanoTime, int maxBuckets) {
    this.allowed = parse(allowlist);
    this.nanoTime = nanoTime;
    this.maxBuckets = maxBuckets;
  }

  /** Whether the client may have one more request answered now. */
  boolean allows(InetAddress client, Limit limit) {
    byte[] address = client.getAddress();
    if (allowed.stream().anyMatch(r -> r.contains(address))) {
      return true;
    }
    byte[] counted = client instanceof Inet6Address ? Arrays.copyOf(address, 8) : address;
    Key key = new Key(limit, Arrays.toString(counted));
    synchronized (this) {
      long now = nanoTime.getAsLong();
      Bucket b = buckets.get(key);
      double tokens =
          b == null
              ? limit.burst
              : Math.min(limit.burst, b.tokens() + (now - b.atNanos()) / NANOS * limit.perSecond);
      boolean allows = tokens >= 1;
      buckets.put(key, new Bucket(allows ? tokens - 1 : tokens, now));
      if (buckets.size() > maxBuckets) {
        buckets.remove(buckets.keySet().iterator().next());
      }
      return allows;
    }
  }

  synchronized int remembered() {
    return buckets.size();
  }

  private static List<Range> parse(String allowlist) {
    List<Range> ranges = new ArrayList<>();
    for (String cidr : allowlist.isBlank() ? new String[0] : allowlist.split(",", -1)) {
      var m = CIDR.matcher(cidr.strip());
      if (!m.matches()) {
        throw bad(cidr, null);
      }
      byte[] address;
      try {
        address = InetAddress.ofLiteral(m.group(1)).getAddress();
      } catch (IllegalArgumentException e) {
        throw bad(cidr, e);
      }
      int bits = Integer.parseInt(m.group(2));
      if (bits > address.length * 8) {
        throw bad(cidr, null);
      }
      ranges.add(new Range(address, bits));
    }
    return List.copyOf(ranges);
  }

  private static IllegalArgumentException bad(String cidr, @Nullable Throwable cause) {
    return new IllegalArgumentException(
        "FC_RATE_ALLOWLIST needs ranges such as 10.0.0.0/8, got: " + cidr, cause);
  }
}
