package firstcert.ct;

import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LogList.LogInfo;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/**
 * Fetches the files of a static-ct-api log (c2sp.org/static-ct-api, c2sp.org/tlog-tiles). It asks
 * once and never waits: failures surface as {@link CtFetchException} subclasses, and the one place
 * that tries again is {@code LogAccess} in app.
 */
public final class TileClient {
  /** Bodies larger than this are rejected, compressed or not (R10). */
  public static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

  /** The path of the checkpoint below the monitoring prefix. */
  public static final String CHECKPOINT = "checkpoint";

  /** Entries in a full tile. */
  public static final int FULL_WIDTH = 256;

  private final HttpClient http;
  private final Duration timeout;
  private final String userAgent;
  private final LongAdder bytesReceived = new LongAdder();

  /**
   * @param userAgent e.g. {@code firstcert/0.1.0 (+https://github.com/<owner>/firstcert)}
   */
  public TileClient(HttpClient http, Duration timeout, String userAgent) {
    this.http = http;
    this.timeout = timeout;
    this.userAgent = userAgent;
  }

  /** Bytes of all response bodies so far, as they came over the network (usually gzip). */
  public long bytesReceived() {
    return bytesReceived.sum();
  }

  /** User-Agent string for a given version. */
  public static String userAgent(String version) {
    return "firstcert/" + version + " (+https://github.com/nirmalraj142007-byte/firstcert)";
  }

  /**
   * A response body.
   *
   * @param raw as it came over the network
   * @param gzip whether {@code raw} is compressed (Content-Encoding)
   * @param content uncompressed; the same array as {@code raw} if that is not compressed
   */
  @SuppressWarnings("ArrayRecordComponent") // never compared
  public record Body(byte[] raw, boolean gzip, byte[] content) {}

  /** Fetches {@code <monitoring prefix>/<path>}, for callers that keep what the log sent. */
  public Body fetch(LogInfo log, String path) {
    return get(log.monitoringPrefix().resolve(path));
  }

  /**
   * Fetches {@code <monitoring prefix>/tile/data/<N>[.p/<W>]}; {@code width} is 1..256, and 256
   * means a full tile.
   */
  public byte[] fetchDataTile(LogInfo log, long tileIndex, int width) {
    return fetch(log, dataTilePath(tileIndex, width)).content();
  }

  /** {@code tile/data/<N>[.p/<W>]} for a data tile. */
  public static String dataTilePath(long tileIndex, int width) {
    return "tile/data/" + encodeTile(tileIndex, width);
  }

  private static String encodeTile(long tileIndex, int width) {
    if (width < 1 || width > FULL_WIDTH) {
      throw new IllegalArgumentException("tile width must be in [1, 256], got " + width);
    }
    String path = encodeIndex(tileIndex);
    return width < FULL_WIDTH ? path + ".p/" + width : path;
  }

  /** {@code tile/0/<N>}: the leaf hashes of the entries in the full data tile N. */
  public static String leafHashTilePath(long tileIndex) {
    return hashTilePath(0, tileIndex, FULL_WIDTH);
  }

  /** {@code tile/<L>/<N>[.p/<W>]} for a hash tile with {@code width} hashes. */
  public static String hashTilePath(int level, long tileIndex, int width) {
    return "tile/" + level + "/" + encodeTile(tileIndex, width);
  }

  /**
   * Encodes a tile index as zero-padded 3-digit path elements, all but the last prefixed with
   * {@code x}: 1234067 becomes {@code x001/x234/067}.
   */
  public static String encodeIndex(long n) {
    if (n < 0) {
      throw new IllegalArgumentException("tile index must be non-negative, got " + n);
    }
    String last = String.format(Locale.ROOT, "%03d", n % 1000);
    StringBuilder sb = new StringBuilder(last);
    for (long rest = n / 1000; rest > 0; rest /= 1000) {
      sb.insert(0, String.format(Locale.ROOT, "x%03d/", rest % 1000));
    }
    return sb.toString();
  }

  private Body get(URI uri) {
    HttpRequest request =
        HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("User-Agent", userAgent)
            .header("Accept-Encoding", "gzip, identity")
            .GET()
            .build();
    HttpResponse<InputStream> response;
    try {
      response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    } catch (HttpTimeoutException e) {
      throw new LogUnavailableException(0, Optional.empty(), "timeout " + uri, e);
    } catch (IOException e) {
      throw new LogUnavailableException(0, Optional.empty(), "I/O error " + uri, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new LogUnavailableException(0, Optional.empty(), "interrupted " + uri, e);
    }
    int status = response.statusCode();
    try (InputStream body = response.body()) {
      if (status == 200) {
        return readBody(response, body, uri);
      }
      if (status == 404) {
        throw new TileNotFoundException(uri.toString());
      }
      if (status == 403) {
        throw new ForbiddenException(
            retryAfter(response.headers().firstValue("Retry-After")), uri.toString());
      }
      if (status == 429 || status >= 500) {
        throw new LogUnavailableException(
            status, retryAfter(response.headers().firstValue("Retry-After")), uri.toString());
      }
      throw new CtFetchException(Reason.UNEXPECTED_STATUS, "status " + status + " " + uri);
    } catch (HttpTimeoutException e) {
      throw new LogUnavailableException(status, Optional.empty(), "timeout reading " + uri, e);
    } catch (IOException e) {
      throw new CtFetchException(Reason.BAD_BODY, "cannot read body of " + uri, e);
    }
  }

  private Body readBody(HttpResponse<InputStream> response, InputStream body, URI uri)
      throws IOException {
    long declared = response.headers().firstValueAsLong("Content-Length").orElse(-1);
    if (declared > MAX_BODY_BYTES) {
      throw new CtFetchException(Reason.TOO_LARGE, declared + " bytes declared by " + uri);
    }
    byte[] raw = readCapped(body, declared, uri);
    bytesReceived.add(raw.length);
    String encoding = response.headers().firstValue("Content-Encoding").orElse("identity").trim();
    if (encoding.equalsIgnoreCase("gzip")) {
      try (InputStream gz = new GZIPInputStream(new ByteArrayInputStream(raw))) {
        return new Body(raw, true, readCapped(gz, gzipContentSize(raw), uri));
      } catch (ZipException e) {
        throw new CtFetchException(Reason.BAD_BODY, "bad gzip from " + uri, e);
      }
    }
    if (!encoding.equalsIgnoreCase("identity")) {
      throw new CtFetchException(Reason.BAD_BODY, "unsupported encoding " + encoding);
    }
    return new Body(raw, false, raw);
  }

  /**
   * Reads at most {@link #MAX_BODY_BYTES}; one byte more means the body is too large.
   *
   * @param expected the size the sender tells, or below 1 if it does not. It only saves growing and
   *     copying the array: a wrong one changes nothing else.
   */
  static byte[] readCapped(InputStream in, long expected, URI uri) throws IOException {
    byte[] buf = new byte[expected > 0 ? (int) Math.min(expected, MAX_BODY_BYTES) : 16 * 1024];
    int size = 0;
    while (true) {
      if (size == buf.length) {
        int next = in.read(); // the end, if the sender told the truth
        if (next < 0) {
          return buf;
        }
        if (size == MAX_BODY_BYTES) {
          throw new CtFetchException(Reason.TOO_LARGE, "over " + MAX_BODY_BYTES + " bytes: " + uri);
        }
        buf = Arrays.copyOf(buf, Math.min(Math.max(2 * size, 16 * 1024), MAX_BODY_BYTES));
        buf[size++] = (byte) next;
      } else {
        int n = in.read(buf, size, buf.length - size);
        if (n < 0) {
          return Arrays.copyOf(buf, size);
        }
        size += n;
      }
    }
  }

  /** The size that the end of a gzip file gives for its content (RFC 1952, ISIZE). */
  private static long gzipContentSize(byte[] gzip) {
    if (gzip.length < 4) {
      return -1;
    }
    return Integer.toUnsignedLong(
        ByteBuffer.wrap(gzip).order(ByteOrder.LITTLE_ENDIAN).getInt(gzip.length - 4));
  }

  /** Parses Retry-After as delta-seconds or an HTTP-date. */
  static Optional<Duration> retryAfter(Optional<String> header) {
    if (header.isEmpty()) {
      return Optional.empty();
    }
    String v = header.get().trim();
    try {
      long seconds = Long.parseLong(v);
      return seconds >= 0 ? Optional.of(Duration.ofSeconds(seconds)) : Optional.empty();
    } catch (NumberFormatException notSeconds) {
      try {
        ZonedDateTime at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME);
        Duration d = Duration.between(ZonedDateTime.now(at.getZone()), at);
        return Optional.of(d.isNegative() ? Duration.ZERO : d);
      } catch (DateTimeParseException notDate) {
        return Optional.empty();
      }
    }
  }
}
