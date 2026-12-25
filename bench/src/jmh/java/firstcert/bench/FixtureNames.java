package firstcert.bench;

import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.NormalizedName;
import firstcert.core.normalize.Normalizer;
import firstcert.ct.CertNames;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LogEntry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

/** Real certificate names out of the saved tiles of the ct module. */
final class FixtureNames {
  static final int COUNT = 1_000;
  private static final long SEED = 42;
  private static final Path TILES =
      Path.of("..", "ct", "src", "test", "resources", "tiles", "sycamore2027h1", "tile", "data");

  private FixtureNames() {}

  /** {@link #COUNT} distinct normalized names, always the same ones. */
  static List<NormalizedName> sample() {
    Normalizer normalizer = new Normalizer();
    Map<String, NormalizedName> distinct = new LinkedHashMap<>();
    for (Path tile : tiles()) {
      for (LogEntry entry : LeafDecoder.decode(read(tile), 0).entries()) {
        for (String raw : CertNames.extract(entry).dnsNames()) {
          if (normalizer.normalize(raw) instanceof Normalized(NormalizedName n)) {
            distinct.putIfAbsent(n.ascii(), n);
          }
        }
      }
    }
    List<NormalizedName> names = new ArrayList<>(distinct.values());
    if (names.size() < COUNT) {
      throw new IllegalStateException("only " + names.size() + " names in " + TILES);
    }
    Collections.shuffle(names, new Random(SEED));
    return List.copyOf(names.subList(0, COUNT));
  }

  private static List<Path> tiles() {
    try (Stream<Path> files = Files.walk(TILES)) {
      return files.filter(Files::isRegularFile).sorted().toList();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list " + TILES, e);
    }
  }

  private static byte[] read(Path file) {
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
  }
}
