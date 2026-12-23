package firstcert.core.match;

import com.google.common.hash.HashFunction;
import com.google.common.hash.Hashing;
import firstcert.core.watchlist.TrancoList;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.LongStream;

/**
 * Tells whether a registrable domain is on the Tranco list, from one 64-bit SipHash-2-4 value per
 * listed domain.
 *
 * <p>The key is secret and drawn anew for each index build: with a known key, an attacker could
 * search for a domain whose value equals that of a listed one and so escape detection. Like the
 * hash base, it goes into the private index file and nowhere else.
 */
final class TrancoFilter {
  final long k0;
  final long k1;

  /** Ascending. */
  final long[] fingerprints;

  private final HashFunction sipHash;

  /** Creates a filter from fingerprints in ascending order, made with the same key. */
  TrancoFilter(long k0, long k1, long[] fingerprints) {
    this.k0 = k0;
    this.k1 = k1;
    this.fingerprints = fingerprints;
    this.sipHash = Hashing.sipHash24(k0, k1);
  }

  /** Fingerprints every registrable domain on the list. */
  static TrancoFilter build(TrancoList list, long k0, long k1) {
    HashFunction sipHash = Hashing.sipHash24(k0, k1);
    LongStream.Builder all = LongStream.builder();
    list.forEachRegistrable((domain, rank) -> all.add(fingerprint(sipHash, domain)));
    long[] fingerprints = all.build().toArray();
    Arrays.sort(fingerprints);
    return new TrancoFilter(k0, k1, fingerprints);
  }

  /** Whether a registrable domain (lowercase punycode) is on the list. */
  boolean contains(String registrable) {
    return Arrays.binarySearch(fingerprints, fingerprint(sipHash, registrable)) >= 0;
  }

  private static long fingerprint(HashFunction sipHash, String registrable) {
    return sipHash.hashString(registrable, StandardCharsets.UTF_8).asLong();
  }
}
