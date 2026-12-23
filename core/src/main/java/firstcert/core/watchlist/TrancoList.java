package firstcert.core.watchlist;

import com.google.common.hash.Hashing;
import com.google.common.net.InternetDomainName;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.ObjIntConsumer;
import java.util.zip.GZIPInputStream;
import org.jspecify.annotations.Nullable;

/** A gzipped Tranco CSV ({@code rank,domain} per line), read once into memory. */
public final class TrancoList {
  private final Path path;
  private final byte[] gzip;

  private TrancoList(Path path, byte[] gzip) {
    this.path = path;
    this.gzip = gzip;
  }

  /** Reads a list file; {@link Watchlist#trancoFile} gives the usual place. */
  public static TrancoList read(Path csvGz) {
    try {
      return new TrancoList(csvGz, Files.readAllBytes(csvGz));
    } catch (NoSuchFileException e) {
      throw new WatchlistException(
          WatchlistException.Reason.TRANCO_MISSING,
          csvGz + " not found; scripts/fetch_tranco.sh downloads it");
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + csvGz, e);
    }
  }

  /** SHA-256 of the gzip file, in hex. */
  public String fileSha256() {
    return Hashing.sha256().hashBytes(gzip).toString();
  }

  /**
   * Checks that this is the file the watchlist was built from.
   *
   * @throws WatchlistException with reason TRANCO_MISMATCH if it is not
   */
  public void requireListOf(Watchlist w) {
    if (!fileSha256().equals(w.trancoFileSha256())) {
      throw new WatchlistException(
          WatchlistException.Reason.TRANCO_MISMATCH,
          path + " has SHA-256 " + fileSha256() + ", the watchlist needs " + w.trancoFileSha256());
    }
  }

  /** Calls {@code each} with the registrable domain and rank of every line that has one. */
  public void forEachRegistrable(ObjIntConsumer<String> each) {
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip), 1 << 16);
        BufferedReader reader =
            new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      String line;
      int number = 0;
      while ((line = reader.readLine()) != null) {
        number++;
        int comma = line.indexOf(',');
        int rank = comma < 1 ? -1 : parseRank(line.substring(0, comma));
        if (rank < 1) {
          throw new WatchlistException(
              WatchlistException.Reason.MALFORMED_TRANCO, path + " line " + number);
        }
        InternetDomainName registrable = registrable(line.substring(comma + 1));
        if (registrable != null) {
          each.accept(registrable.toString(), rank);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + path, e);
    }
  }

  private static int parseRank(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return -1; // reported by the caller, with the line number
    }
  }

  /** Null for public suffixes such as blogspot.com, which nobody can register, and non-names. */
  private static @Nullable InternetDomainName registrable(String domain) {
    String lower = domain.toLowerCase(Locale.ROOT);
    if (!InternetDomainName.isValid(lower)) {
      return null;
    }
    InternetDomainName name = InternetDomainName.from(lower);
    return name.isUnderPublicSuffix() ? name.topPrivateDomain() : null;
  }
}
