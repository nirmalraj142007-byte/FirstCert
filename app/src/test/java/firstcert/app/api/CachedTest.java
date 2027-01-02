package firstcert.app.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CachedTest {
  private final AtomicLong clock = new AtomicLong();
  private final List<Integer> loaded = new ArrayList<>();

  private Cached<Integer, String> cache() {
    return new Cached<>(
        2,
        k -> {
          loaded.add(k);
          if (k < 0) {
            throw new IllegalStateException("no database");
          }
          return k + "/" + loaded.size();
        },
        v -> v.startsWith("7/"),
        clock::get);
  }

  @Test
  void anAnswerIsKeptForTenSecondsAndAFinalOneForGood() {
    Cached<Integer, String> c = cache();
    assertEquals("1/1", c.get(1));
    assertEquals("7/2", c.get(7));
    clock.set(Cached.TTL.toNanos() - 1);
    assertEquals("1/1", c.get(1));
    clock.incrementAndGet();
    assertEquals("1/3", c.get(1));
    assertEquals("7/2", c.get(7));
  }

  @Test
  void theOneThatNobodyAskedForTheLongestGoesFirst() {
    Cached<Integer, String> c = cache();
    c.get(1);
    c.get(2);
    c.get(1);
    c.get(3);
    c.get(1);
    c.get(2);
    assertEquals(List.of(1, 2, 3, 2), loaded);
  }

  @Test
  void aFailureIsNotKept() {
    Cached<Integer, String> c = cache();
    assertThrows(IllegalStateException.class, () -> c.get(-1));
    assertThrows(IllegalStateException.class, () -> c.get(-1));
    assertEquals(List.of(-1, -1), loaded);
  }

  @Test
  void manyThatAskAtOnceLoadItOnce() throws Exception {
    AtomicInteger loads = new AtomicInteger();
    Cached<String, Integer> c =
        new Cached<>(
            2,
            k -> {
              try {
                Thread.sleep(100);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return loads.incrementAndGet();
            },
            v -> false);
    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<Integer>> answers = new ArrayList<>();
      for (int i = 0; i < 100; i++) {
        answers.add(threads.submit(() -> c.get("key")));
      }
      for (Future<Integer> a : answers) {
        assertEquals(1, a.get());
      }
    }
  }
}
