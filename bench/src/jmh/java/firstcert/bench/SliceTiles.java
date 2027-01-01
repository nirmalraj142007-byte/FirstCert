package firstcert.bench;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/** Uncompressed data tiles of the two hours that {@code make fixtures} saves. */
final class SliceTiles {
  /** Tiles that are used, evenly spread over the slice. */
  static final int COUNT = 8;

  private SliceTiles() {}

  /**
   * @param root the root of the repository
   */
  static List<byte[]> sample(Path root) {
    Path dir = root.resolve("fixtures/slice/sycamore2027h1/tile/data");
    if (!Files.isDirectory(dir)) {
      throw new IllegalStateException("no " + dir + ": run make fixtures first");
    }
    List<Path> files;
    try (Stream<Path> found = Files.walk(dir)) {
      files = found.filter(Files::isRegularFile).sorted().toList();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list " + dir, e);
    }
    if (files.size() < COUNT) {
      throw new IllegalStateException("only " + files.size() + " tiles in " + dir);
    }
    List<byte[]> tiles = new ArrayList<>();
    for (int i = 0; i < COUNT; i++) {
      tiles.add(read(files.get((int) ((long) i * files.size() / COUNT))));
    }
    return tiles;
  }

  private static byte[] read(Path file) {
    try {
      byte[] raw = Files.readAllBytes(file);
      if (!file.toString().endsWith(".gz")) {
        return raw;
      }
      try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(raw))) {
        return in.readAllBytes();
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
  }
}
