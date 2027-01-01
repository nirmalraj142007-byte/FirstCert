package firstcert.app.fixtures;

import firstcert.ct.CtFetchException;
import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LogFiles;
import firstcert.ct.TileClient.Body;
import firstcert.ct.TileNotFoundException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Files of a log as the log sent them, in its own path layout. What came with {@code
 * Content-Encoding: gzip} is kept compressed under its path plus {@code .gz}, so that it can be
 * served again byte for byte. Thread-safe.
 *
 * @param dir the directory of the log, with {@code checkpoint} and {@code tile/}
 */
public record SavedLog(Path dir) {
  private static final String GZIP = ".gz";

  /** What a static-ct-api log serves: the checkpoint, data tiles and hash tiles. */
  private static final Pattern PATH =
      Pattern.compile("checkpoint|tile/(data|[0-9]{1,2})/(x[0-9]{3}/)*[0-9]{3}(\\.p/[0-9]{1,3})?");

  /** A saved file. */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  public record Saved(byte[] raw, boolean gzip) {}

  /** Whether a path, without a slash in front, is one that a log can have. */
  public static boolean isLogPath(String path) {
    return PATH.matcher(path).matches();
  }

  /** The size on disk, or -1 if the file is not there. */
  public long size(String path) throws IOException {
    for (Path file : new Path[] {plain(path), compressed(path)}) {
      if (Files.isRegularFile(file)) {
        return Files.size(file);
      }
    }
    return -1;
  }

  /** The file as the log sent it. */
  public Optional<Saved> read(String path) throws IOException {
    if (Files.isRegularFile(plain(path))) {
      return Optional.of(new Saved(Files.readAllBytes(plain(path)), false));
    }
    if (Files.isRegularFile(compressed(path))) {
      return Optional.of(new Saved(Files.readAllBytes(compressed(path)), true));
    }
    return Optional.empty();
  }

  /** The uncompressed content of a file. */
  public Optional<byte[]> content(String path) throws IOException {
    Optional<Saved> saved = read(path);
    if (saved.isEmpty() || !saved.get().gzip()) {
      return saved.map(Saved::raw);
    }
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(saved.get().raw()))) {
      return Optional.of(in.readAllBytes());
    }
  }

  /** The saved logs in a directory, each in one with its name. */
  public static LogFiles filesIn(Path root) {
    return (log, path) -> {
      try {
        return new SavedLog(root.resolve(log.name()))
            .content(path)
            .orElseThrow(() -> new TileNotFoundException(path + " in " + root));
      } catch (IOException e) {
        throw new CtFetchException(Reason.BAD_BODY, path + " in " + root, e);
      }
    };
  }

  /** Saves a file; it is there completely or not at all, also after a crash of this process. */
  public void write(String path, Body body) throws IOException {
    Path file = body.gzip() ? compressed(path) : plain(path);
    Files.createDirectories(file.resolveSibling("."));
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    Files.write(tmp, body.raw());
    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
  }

  private Path plain(String path) {
    if (!isLogPath(path)) {
      throw new IllegalArgumentException("not a path of a log: " + path);
    }
    return dir.resolve(path);
  }

  private Path compressed(String path) {
    Path file = plain(path);
    return file.resolveSibling(file.getFileName() + GZIP);
  }
}
