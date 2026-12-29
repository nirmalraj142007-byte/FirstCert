package firstcert.core.score;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** The weight of every feature that has one, by its 32 bits. Thread-safe. */
final class PieceWeights {
  private static final int RECORD_BYTES = Integer.BYTES + Float.BYTES;

  private final int[] keys;

  /** NaN marks an empty place. */
  private final float[] weights;

  private final int shift;
  private final int size;

  /**
   * @param file for each feature 4 bytes and its weight as a float, big endian, in ascending order
   *     of the features as signed integers
   */
  PieceWeights(byte[] file) {
    ScorerConfig.check(file.length > 0 && file.length % RECORD_BYTES == 0, "bad weights file");
    size = file.length / RECORD_BYTES;
    int bits = Integer.SIZE - Integer.numberOfLeadingZeros(2 * size);
    shift = Integer.SIZE - bits;
    keys = new int[1 << bits];
    weights = new float[1 << bits];
    Arrays.fill(weights, Float.NaN);
    ByteBuffer in = ByteBuffer.wrap(file);
    long previous = Long.MIN_VALUE;
    while (in.hasRemaining()) {
      int feature = in.getInt();
      float weight = in.getFloat();
      ScorerConfig.check(feature > previous, "weights not in order");
      ScorerConfig.check(Float.isFinite(weight), "a weight is not a number");
      previous = feature;
      int at = place(feature);
      while (!Float.isNaN(weights[at])) {
        at = at + 1 & keys.length - 1;
      }
      keys[at] = feature;
      weights[at] = weight;
    }
  }

  private int place(int feature) {
    return (feature * 0x9E3779B9) >>> shift;
  }

  /** 0 for a feature without a weight. */
  float of(int feature) {
    for (int at = place(feature); ; at = at + 1 & keys.length - 1) {
      float weight = weights[at];
      if (Float.isNaN(weight)) {
        return 0;
      }
      if (keys[at] == feature) {
        return weight;
      }
    }
  }

  int size() {
    return size;
  }
}
