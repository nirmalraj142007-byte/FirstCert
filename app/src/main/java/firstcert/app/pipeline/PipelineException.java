package firstcert.app.pipeline;

import org.jspecify.annotations.Nullable;

/** A run stopped before it was complete. */
public final class PipelineException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** What stopped the run. */
  public enum Reason {
    /** A tile could not be fetched. */
    FETCH_FAILED,
    /** A worker failed outside the sink. */
    PROCESSING_FAILED,
    /** The sink did not take a batch. */
    SINK_FAILED,
    /** The thread that called {@code run} was interrupted. */
    INTERRUPTED,
    /** The caller asked the run to stop, because the unit is given up. */
    STOPPED,
    /** Entries were lost or counted twice. */
    WRONG_TOTAL
  }

  private final Reason reason;

  public PipelineException(Reason reason, String message, @Nullable Throwable cause) {
    super(reason + ": " + message, cause);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
