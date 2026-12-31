package firstcert.app.coord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import java.util.SortedSet;
import java.util.TreeSet;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

/** The tracker against a sorted set of finished batches, looked at after every step. */
class WatermarkModelProperties {
  @Property
  void answersEqualAModel(
      @ForAll @IntRange(min = 1, max = 60) int batches,
      @ForAll @IntRange(min = 1, max = 300) int batchEntries,
      @ForAll @IntRange(min = 1, max = 6) int commitBatches,
      @ForAll @IntRange(max = 1_000_000) int start,
      @ForAll Random random) {
    // The last batch may be smaller.
    long end = start + (long) batches * batchEntries - random.nextInt(batchEntries);
    WatermarkTracker tracker = new WatermarkTracker(start, end, batchEntries, commitBatches);
    List<Long> order = new ArrayList<>();
    for (int i = 0; i < batches; i++) {
      long batch = start + (long) i * batchEntries;
      order.add(batch);
      if (random.nextInt(4) == 0) {
        order.add(batch); // finished twice
      }
    }
    Collections.shuffle(order, random);

    TreeSet<Long> model = new TreeSet<>();
    long committed = start;
    assertEquals(start, tracker.contiguousDoneUpto());
    for (long batch : order) {
      tracker.complete(batch);
      model.add(batch);
      long prefix = prefix(model, start, end, batchEntries);
      assertEquals(prefix, tracker.contiguousDoneUpto());

      long next = Math.min(end, committed + (long) commitBatches * batchEntries);
      boolean ready = committed < end && prefix >= next;
      OptionalLong got = tracker.nextCommittableEnd(committed);
      assertEquals(ready ? OptionalLong.of(next) : OptionalLong.empty(), got);
      if (got.isPresent() && random.nextBoolean()) {
        committed = got.getAsLong();
      }
    }
    assertEquals(end, tracker.contiguousDoneUpto());
    while (tracker.nextCommittableEnd(committed).isPresent()) {
      committed = tracker.nextCommittableEnd(committed).getAsLong();
    }
    assertEquals(end, committed);
  }

  private static long prefix(SortedSet<Long> model, long start, long end, int batchEntries) {
    long upTo = start;
    for (long batch : model) {
      if (batch != upTo) {
        break;
      }
      upTo += batchEntries;
    }
    return Math.min(upTo, end);
  }

  @Example
  void onlyStartsOfBatchesOfTheUnit() {
    WatermarkTracker tracker = new WatermarkTracker(256, 1024, 256, 4);
    for (long bad : new long[] {0, 255, 257, 1024, 1280}) {
      assertThrows(IllegalArgumentException.class, () -> tracker.complete(bad));
    }
    assertEquals(256, tracker.contiguousDoneUpto());
  }
}
