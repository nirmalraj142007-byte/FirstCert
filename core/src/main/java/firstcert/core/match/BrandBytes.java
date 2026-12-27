package firstcert.core.match;

import firstcert.core.watchlist.Brand;
import firstcert.core.watchlist.Watchlist;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** The brand labels of a watchlist, one after the other in one array. */
final class BrandBytes {
  final byte[] bytes;

  /** Where the label of each brand id starts. */
  final int[] offset;

  final int[] length;

  BrandBytes(byte[] bytes, int[] offset, int[] length) {
    this.bytes = bytes;
    this.offset = offset;
    this.length = length;
  }

  static BrandBytes of(Watchlist w) {
    List<Brand> brands = w.brands();
    int n = brands.size();
    int[] offset = new int[n];
    int[] length = new int[n];
    int total = 0;
    for (int i = 0; i < n; i++) {
      offset[i] = total;
      length[i] = brands.get(i).label().length();
      total += length[i];
    }
    byte[] bytes = new byte[total];
    for (int i = 0; i < n; i++) {
      byte[] label = brands.get(i).label().getBytes(StandardCharsets.US_ASCII);
      System.arraycopy(label, 0, bytes, offset[i], label.length);
    }
    return new BrandBytes(bytes, offset, length);
  }

  /** The smallest power of two that is at least {@code n}. */
  static int nextPowerOfTwo(int n) {
    return n <= 1 ? 1 : Integer.highestOneBit(n - 1) << 1;
  }
}
