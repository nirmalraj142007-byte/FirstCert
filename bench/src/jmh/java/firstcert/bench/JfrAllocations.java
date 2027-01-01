package firstcert.bench;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;
import org.jspecify.annotations.Nullable;

/**
 * Allocated bytes of a recording by the line of our code that asked for them, as CSV. {@code jfr
 * view allocation-by-site} gives only percentages, which cannot be compared between two runs.
 *
 * <p>The bytes are estimates: the JVM samples allocations, and each sample stands for everything
 * that its thread has allocated since the last one.
 */
public final class JfrAllocations {
  private JfrAllocations() {}

  /**
   * Prints all sites with at least a thousandth of the bytes, the largest first, and the total.
   *
   * @param args the recording, and run id, env and commit for the last three columns
   */
  public static void main(String[] args) throws IOException {
    Map<String, Long> bySite = new HashMap<>();
    long total = 0;
    try (RecordingFile file = new RecordingFile(Path.of(args[0]))) {
      while (file.hasMoreEvents()) {
        RecordedEvent e = file.readEvent();
        if (e.getEventType().getName().equals("jdk.ObjectAllocationSample")) {
          long bytes = e.getLong("weight");
          total += bytes;
          bySite.merge(site(e), bytes, Long::sum);
        }
      }
    }
    String origin = String.join(",", args[1], args[2], args[3]);
    System.out.println("site,bytes,run_id,env,git_sha");
    System.out.printf(Locale.ROOT, "total,%d,%s%n", total, origin);
    long least = total / 1_000;
    bySite.entrySet().stream()
        .filter(s -> s.getValue() >= least)
        .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
        .forEach(
            s -> System.out.printf(Locale.ROOT, "%s,%d,%s%n", s.getKey(), s.getValue(), origin));
  }

  /** The innermost method of ours, and what it called: "TileClient.readCapped > Arrays.copyOf". */
  private static String site(RecordedEvent e) {
    if (e.getStackTrace() == null) {
      return "unknown";
    }
    List<RecordedFrame> frames = e.getStackTrace().getFrames();
    for (int i = 0; i < frames.size(); i++) {
      String type = type(frames.get(i).getMethod());
      if (type != null && type.startsWith("firstcert.")) {
        String site = name(frames.get(i));
        return i == 0 ? site : site + " > " + name(frames.get(i - 1));
      }
    }
    return "outside our code: " + name(frames.getFirst());
  }

  private static @Nullable String type(@Nullable RecordedMethod m) {
    return m == null ? null : m.getType().getName();
  }

  private static String name(RecordedFrame f) {
    String type = type(f.getMethod());
    return type == null
        ? "unknown"
        : type.substring(type.lastIndexOf('.') + 1) + "." + f.getMethod().getName();
  }
}
