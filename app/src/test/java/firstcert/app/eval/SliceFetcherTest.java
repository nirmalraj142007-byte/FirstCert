package firstcert.app.eval;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.ct.CertNames;
import firstcert.ct.CtFetchException;
import firstcert.ct.FileTileSource;
import firstcert.ct.LogEntry;
import firstcert.ct.LogList;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.TileSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs on the saved tiles, repeated so that several files are needed. */
class SliceFetcherTest {
  private static final long FIXTURE = 7_600_365;
  private static final long FROM = 1_000;
  private static final long TO = FROM + 2 * SliceFetcher.CHUNK_TILES + 3;

  private final AtomicInteger fetches = new AtomicInteger();
  private final TileSource fixtures = new FileTileSource(Path.of("../ct/src/test/resources/tiles"));
  private final TileSource source =
      (log, tile, width) -> {
        fetches.incrementAndGet();
        return fixtures.fetch(log, FIXTURE + tile % 5, width);
      };
  private final LogInfo log = sycamore();

  private static LogInfo sycamore() {
    try (InputStream in = Files.newInputStream(Path.of("../data/ct/log_list.json"))) {
      return LogList.byName(LogList.parse(in), "sycamore2027h1");
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @Test
  void keepsWhatMatchingNeeds(@TempDir Path dir) throws IOException {
    SliceFetcher.Result r = new SliceFetcher(source, log, 4).fetch(dir, FROM, TO);
    assertEquals(new SliceFetcher.Result(3, 0, (TO - FROM) * 256, 0), r);

    List<SliceEntry> read = new ArrayList<>();
    for (Path file : SliceFetcher.files(dir, FROM, TO)) {
      SliceFile.read(file, log.name(), read::add);
    }
    assertEquals((TO - FROM) * 256, read.size());
    List<LogEntry> expected = fixtures.fetch(log, FIXTURE + FROM % 5, 256).entries();
    for (int i = 0; i < 256; i++) {
      LogEntry e = expected.get(i);
      SliceEntry s = read.get(i);
      assertEquals(e.index(), s.index());
      assertEquals(e.timestampMillis(), s.timeMillis());
      assertArrayEquals(e.leafHash(), s.leafHash());
      List<String> names = new ArrayList<>(CertNames.extract(e).dnsNames());
      CertNames.extract(e).commonName().ifPresent(names::add);
      assertEquals(names, s.names());
    }
  }

  @Test
  void anInterruptedDownloadGoesOnWhereItStopped(@TempDir Path dir) throws IOException {
    TileSource breaksOff =
        (log, tile, width) -> {
          if (tile == FROM + SliceFetcher.CHUNK_TILES + 5) {
            throw new CtFetchException(CtFetchException.Reason.UNAVAILABLE, "gone");
          }
          return source.fetch(log, tile, width);
        };
    assertThrows(
        IllegalStateException.class,
        () -> new SliceFetcher(breaksOff, log, 1).fetch(dir, FROM, TO));
    assertTrue(Files.exists(SliceFetcher.files(dir, FROM, TO).getFirst()));

    fetches.set(0);
    SliceFetcher.Result r = new SliceFetcher(source, log, 1).fetch(dir, FROM, TO);
    assertEquals(1, r.skipped());
    assertEquals(SliceFetcher.CHUNK_TILES + 3, fetches.get());
    try (var files = Files.list(dir)) {
      assertTrue(files.noneMatch(f -> f.toString().endsWith(".tmp")));
    }
  }

  @Test
  void aCutOffFileIsNotRead(@TempDir Path dir) throws IOException {
    new SliceFetcher(source, log, 1).fetch(dir, FROM, FROM + 1);
    Path file = SliceFetcher.files(dir, FROM, FROM + 1).getFirst();
    assertThrows(IOException.class, () -> SliceFile.read(file, "other", e -> {}));
    byte[] bytes = Files.readAllBytes(file);
    Files.write(file, Arrays.copyOf(bytes, bytes.length - 20));
    assertThrows(IOException.class, () -> SliceFile.read(file, log.name(), e -> {}));
  }

  @Test
  void aSampleTellsItsSize() throws IOException {
    SliceFetcher.Sample s = new SliceFetcher(source, log, 2).measure(List.of(5L, 91L, 402L));
    assertEquals(3, s.tiles());
    assertEquals(768, s.entries());
    assertTrue(s.fileBytes() > 768 * 32, "leaf hashes do not compress");
  }
}
