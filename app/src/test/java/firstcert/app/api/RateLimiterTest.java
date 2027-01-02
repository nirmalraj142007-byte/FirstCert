package firstcert.app.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.api.RateLimiter.Limit;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RateLimiterTest {
  private static final InetAddress CLIENT = InetAddress.ofLiteral("203.0.113.9");

  private final AtomicLong clock = new AtomicLong(-5);

  private RateLimiter limiter(String allowlist) {
    return new RateLimiter(allowlist, clock::get, 3);
  }

  private void pass(Duration time) {
    clock.addAndGet(time.toNanos());
  }

  private static int allowed(RateLimiter r, InetAddress client, Limit limit, int requests) {
    int n = 0;
    for (int i = 0; i < requests; i++) {
      n += r.allows(client, limit) ? 1 : 0;
    }
    return n;
  }

  @Test
  void theFortyFirstRequestOfABurstIsRefused() {
    RateLimiter r = limiter("");
    assertEquals(40, allowed(r, CLIENT, Limit.NORMAL, 40));
    assertFalse(r.allows(CLIENT, Limit.NORMAL));
    pass(Duration.ofMillis(49));
    assertFalse(r.allows(CLIENT, Limit.NORMAL));
    pass(Duration.ofMillis(2)); // 20 a second
    assertTrue(r.allows(CLIENT, Limit.NORMAL));
    assertFalse(r.allows(CLIENT, Limit.NORMAL));
    pass(Duration.ofHours(1)); // never more than the burst
    assertEquals(40, allowed(r, CLIENT, Limit.NORMAL, 100));
  }

  @Test
  void allowlistedAddressesAreNeverLimited() {
    RateLimiter r = limiter("203.0.113.8/31, 2001:db8::/33");
    for (String client : List.of("203.0.113.9", "203.0.113.8", "2001:db8:7fff::1")) {
      assertEquals(1_000, allowed(r, InetAddress.ofLiteral(client), Limit.NORMAL, 1_000), client);
    }
    for (String client : List.of("203.0.113.10", "203.0.113.7", "2001:db8:8000::1")) {
      assertEquals(40, allowed(r, InetAddress.ofLiteral(client), Limit.NORMAL, 1_000), client);
    }
    assertEquals(100, allowed(limiter("0.0.0.0/0"), CLIENT, Limit.NORMAL, 100));
  }

  @Test
  void twoPagesThatPollOnceASecondAreNotLimited() {
    RateLimiter r = limiter("");
    for (int second = 0; second < 600; second++) {
      assertEquals(2, allowed(r, CLIENT, Limit.CLUSTER, 2));
      pass(Duration.ofMillis(second % 2 == 0 ? 800 : 1_200)); // irregular
    }
    // Ten times as many are.
    int answered = 0;
    for (int second = 0; second < 60; second++) {
      answered += allowed(r, CLIENT, Limit.CLUSTER, 20);
      pass(Duration.ofSeconds(1));
    }
    assertTrue(answered <= 2 * 60 + 10, "answered " + answered);
    assertEquals(40, allowed(r, CLIENT, Limit.NORMAL, 100), "the other requests count apart");
  }

  @Test
  void anIpv6NetworkIsOneClient() {
    RateLimiter r = limiter("");
    int answered = 0;
    for (int i = 0; i < 100; i++) {
      answered +=
          allowed(
              r, InetAddress.ofLiteral("2001:db8:1:2::" + Integer.toHexString(i)), Limit.NORMAL, 1);
    }
    assertEquals(40, answered);
    assertEquals(1, r.remembered());
    assertTrue(r.allows(InetAddress.ofLiteral("2001:db8:1:3::1"), Limit.NORMAL));
  }

  @Test
  void onlyTheClientsOfTheLastTimeAreRemembered() {
    RateLimiter r = limiter("");
    allowed(r, CLIENT, Limit.NORMAL, 40);
    for (int i = 0; i < 50; i++) {
      r.allows(InetAddress.ofLiteral("198.51.100." + i), Limit.NORMAL);
      assertFalse(r.allows(CLIENT, Limit.NORMAL), "the busy client is not forgotten");
      assertTrue(r.remembered() <= 3);
    }
  }

  @Test
  void refusesAnAllowlistThatIsNoListOfRanges() {
    for (String bad :
        List.of("10.0.0.1", "10.0.0.0/33", "::/129", "example.com/8", "10.0.0.0/8,", "1.2.3/8/8")) {
      assertThrows(IllegalArgumentException.class, () -> limiter(bad), bad);
    }
  }
}
