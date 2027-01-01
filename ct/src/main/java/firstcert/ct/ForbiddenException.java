package firstcert.ct;

import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The log answered 403. That alone does not tell what it means: some logs say so for a file that
 * they do not have, and any log may refuse a client that asks for too much. Whoever knows the size
 * of the signed tree can tell the two apart, see {@link TilePath}.
 */
public final class ForbiddenException extends CtFetchException {
  private static final long serialVersionUID = 1L;

  private final @Nullable Duration retryAfter;

  public ForbiddenException(Optional<Duration> retryAfter, String url) {
    super(Reason.FORBIDDEN, "status 403 " + url);
    this.retryAfter = retryAfter.orElse(null);
  }

  public Optional<Duration> retryAfter() {
    return Optional.ofNullable(retryAfter);
  }
}
