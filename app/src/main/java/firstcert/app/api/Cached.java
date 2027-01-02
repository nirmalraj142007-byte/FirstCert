package firstcert.app.api;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * Answers of the database that many requests share. However many ask for the same one at the same
 * time, it is loaded once. A failure is not kept. Thread-safe.
 */
final class Cached<K, V> {
  /** How long an answer may be old that can still change. */
  static final Duration TTL = Duration.ofSeconds(10);

  private static final class Slot<V> {
    @GuardedBy("this")
    @Nullable V value;

    @GuardedBy("this")
    long loadedNanos;
  }

  private final Function<K, V> loader;
  private final Predicate<V> isFinal;
  private final LongSupplier nanoTime;

  @GuardedBy("slots")
  private final Map<K, Slot<V>> slots;

  /**
   * @param size answers to keep; of more, those that nobody asked for the longest go first
   * @param isFinal whether an answer can never change, and is kept without a time limit
   */
  Cached(int size, Function<K, V> loader, Predicate<V> isFinal) {
    this(size, loader, isFinal, System::nanoTime);
  }

  Cached(int size, Function<K, V> loader, Predicate<V> isFinal, LongSupplier nanoTime) {
    this.loader = loader;
    this.isFinal = isFinal;
    this.nanoTime = nanoTime;
    this.slots =
        new LinkedHashMap<>(16, 0.75f, true) {
          private static final long serialVersionUID = 1L;

          @Override
          protected boolean removeEldestEntry(Map.Entry<K, Slot<V>> eldest) {
            return size() > size;
          }
        };
  }

  V get(K key) {
    Slot<V> slot;
    synchronized (slots) {
      slot = slots.computeIfAbsent(key, k -> new Slot<>());
    }
    synchronized (slot) { // virtual threads that wait here keep no carrier thread since JDK 24
      V value = slot.value;
      if (value == null
          || (!isFinal.test(value) && nanoTime.getAsLong() - slot.loadedNanos >= TTL.toNanos())) {
        value = loader.apply(key);
        slot.value = value;
        slot.loadedNanos = nanoTime.getAsLong();
      }
      return value;
    }
  }
}
