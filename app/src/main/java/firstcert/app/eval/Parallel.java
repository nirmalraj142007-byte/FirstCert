package firstcert.app.eval;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/** Runs work over slices and long text files on several threads; the first failure stops it. */
final class Parallel {
  private static final int CHUNK = 5_000;

  private Parallel() {}

  /** What to do with some lines of a file. */
  @FunctionalInterface
  interface Lines {
    void accept(List<String> lines) throws IOException;
  }

  static void run(List<Callable<Void>> tasks, int threads) throws IOException {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Void>> runs = new ArrayList<>();
      for (Callable<Void> task : tasks) {
        runs.add(pool.submit(task));
      }
      for (Future<Void> run : runs) {
        run.get();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    } catch (ExecutionException e) {
      throw new IOException("the work stopped", e.getCause());
    } finally {
      pool.shutdownNow();
      pool.close();
    }
  }

  /** Gives the lines of a file in groups to {@code each}, in no order. */
  static void lines(Path file, int threads, Lines each) throws IOException {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    Semaphore waiting = new Semaphore(4 * threads);
    List<Future<Void>> runs = new ArrayList<>();
    try (BufferedReader in = Files.newBufferedReader(file)) {
      List<String> chunk = new ArrayList<>(CHUNK);
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        chunk.add(line);
        if (chunk.size() == CHUNK) {
          runs.add(submit(pool, waiting, chunk, each));
          chunk = new ArrayList<>(CHUNK);
        }
      }
      runs.add(submit(pool, waiting, chunk, each));
      for (Future<Void> run : runs) {
        run.get();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    } catch (ExecutionException e) {
      throw new IOException("cannot work on " + file, e.getCause());
    } finally {
      pool.shutdownNow();
      pool.close();
    }
  }

  private static Future<Void> submit(
      ExecutorService pool, Semaphore waiting, List<String> lines, Lines each)
      throws InterruptedException {
    waiting.acquire();
    return pool.submit(() -> {
      try {
        each.accept(lines);
        return null;
      } finally {
        waiting.release();
      }
    });
  }
}
