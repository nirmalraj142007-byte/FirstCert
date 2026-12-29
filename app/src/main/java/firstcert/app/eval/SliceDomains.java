package firstcert.app.eval;

import firstcert.app.eval.Tuner.Slice;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/** The registrable domains of a slice, with the time of their first log entry in it. */
public final class SliceDomains {
  private SliceDomains() {}

  /**
   * Writes domain, time in ms, and 1 if its suffix is from the private part of the Public Suffix
   * List (shared hosting), else 0; sorted.
   *
   * @return the number of domains
   */
  public static int write(List<Slice> slices, int threads, Path out) throws IOException {
    Map<String, Long> first = new ConcurrentHashMap<>();
    Normalizer normalizer = new Normalizer();
    List<Callable<Void>> tasks = new ArrayList<>();
    for (Slice slice : slices) {
      for (Path file : slice.files()) {
        tasks.add(() -> {
          SliceFile.read(
              file,
              slice.log(),
              e -> {
                if (e.timeMillis() < slice.fromMillis() || e.timeMillis() >= slice.toMillis()) {
                  return;
                }
                for (String s : e.names()) {
                  if (normalizer.normalize(s) instanceof Normalized(NormalizedName n)) {
                    first.merge(n.registrable(), e.timeMillis(), Math::min);
                  }
                }
              });
          return null;
        });
      }
    }
    Parallel.run(tasks, threads);
    List<String> lines = new ArrayList<>(first.size());
    first.forEach((domain, time) ->
        lines.add(domain + "\t" + time + "\t" + (Normalizer.isPrivateSuffix(domain) ? 1 : 0)));
    lines.sort(null);
    Files.write(out, lines);
    return lines.size();
  }
}
