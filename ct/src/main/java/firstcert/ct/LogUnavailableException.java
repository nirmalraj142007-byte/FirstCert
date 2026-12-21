package firstcert.ct;

import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The log is temporarily unavailable: 429, 5xx, a timeout or a connection failure. {@code status}
 * is 0 when no HTTP response was received.
 */
public final class LogUnavailableException extends CtFetchException {
  private static final long serialVersionUID = 1L;

  private final int status;
  private final @Nullable Duration retryAfter;

  public LogUnavailableException(int status, Optional<Duration> retryAfter, String message) {
    super(Reason.UNAVAILABLE, "status " + status + " " + message);
    this.status = status;
    this.retryAfter = retryAfter.orElse(null);
  }

  public LogUnavailableException(
      int status, Optional<Duration> retryAfter, String message, Throwable cause) {
    super(Reason.UNAVAILABLE, "status " + status + " " + message, cause);
    this.status = status;
    this.retryAfter = retryAfter.orElse(null);
  }

  public int status() {
    return status;
  }

  public Optional<Duration> retryAfter() {
    return Optional.ofNullable(retryAfter);
  }
}
