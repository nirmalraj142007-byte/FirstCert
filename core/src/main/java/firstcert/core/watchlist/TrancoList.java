package firstcert.core.watchlist;

import com.google.common.hash.HashFunction;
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
import java.util.Arrays;
import java.util.Locale;
import java.util.function.ObjIntConsumer;
import java.util.stream.LongStream;
import java.util.zip.GZIPInputStream;
import org.jspecify.annotations.Nullable;

/** A gzipped Tranco CSV ({@code rank,domain} per line), read once into memory. */
final class TrancoList {
  /**
   * Fixed SipHash-2-4 key (bytes 00..0f, the reference key of the SipHash paper). It is public: the
   * same list must give the same fingerprints on every machine.
   */
  private static final HashFunction SIP_HASH =
      Hashing.sipHash24(0x0706050403020100L, 0x0f0e0d0c0b0a0908L);

  private final Path path;
  private final byte[] gzip;

  private TrancoList(Path path, byte[] gzip) {
    this.path = path;
    this.gzip = gzip;
  }

  static TrancoList read(Path csvGz) {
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
  String fileSha256() {
    return Hashing.sha256().hashBytes(gzip).toString();
  }

  /** Calls {@code each} with the registrable domain and rank of every line that has one. */
  void forEachRegistrable(ObjIntConsumer<InternetDomainName> each) {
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
          each.accept(registrable, rank);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + path, e);
    }
  }

  /** Sorted, distinct fingerprints of every registrable domain on the list. */
  long[] fingerprints() {
    LongStream.Builder all = LongStream.builder();
    forEachRegistrable((domain, rank) -> all.add(fingerprint(domain.toString())));
    return sortedDistinct(all.build().toArray());
  }

  static long fingerprint(String registrable) {
    return SIP_HASH.hashString(registrable, StandardCharsets.UTF_8).asLong();
  }

  private static long[] sortedDistinct(long[] values) {
    Arrays.sort(values);
    int n = 0;
    for (long v : values) {
      if (n == 0 || values[n - 1] != v) {
        values[n++] = v;
      }
    }
    return Arrays.copyOf(values, n);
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
