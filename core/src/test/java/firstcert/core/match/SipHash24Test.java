package firstcert.core.match;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.hash.Hashing;
import java.util.Arrays;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

class SipHash24Test {
  /** The worked example of the SipHash paper's appendix: key and input are 0, 1, 2, ... */
  @Test
  void givesThePublishedValue() {
    byte[] input = new byte[16];
    for (int i = 0; i < input.length; i++) {
      input[i] = (byte) i;
    }
    assertEquals(
        0xa129ca6149be45e5L, SipHash24.hash(0x0706050403020100L, 0x0f0e0d0c0b0a0908L, input, 15));
  }

  @Property
  void equalsGuavaForRandomKeysAndInputs(
      @ForAll long k0, @ForAll long k1, @ForAll @Size(max = 200) byte[] input) {
    byte[] buffer = Arrays.copyOf(input, SipHash24.bufferSize(input.length));
    assertEquals(
        Hashing.sipHash24(k0, k1).hashBytes(input).asLong(),
        SipHash24.hash(k0, k1, buffer, input.length));
  }

  @Test
  void equalsGuavaForEveryLengthWhateverFollowsTheString() {
    Random random = new Random(1);
    for (int length = 0; length <= 64; length++) {
      for (int i = 0; i < 50; i++) {
        byte[] buffer = new byte[SipHash24.bufferSize(length)];
        random.nextBytes(buffer);
        long k0 = random.nextLong();
        long k1 = random.nextLong();
        assertEquals(
            Hashing.sipHash24(k0, k1).hashBytes(Arrays.copyOf(buffer, length)).asLong(),
            SipHash24.hash(k0, k1, buffer, length));
      }
    }
  }
}
