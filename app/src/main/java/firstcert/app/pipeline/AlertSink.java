package firstcert.app.pipeline;

import java.util.List;

/** Receives the alerts of a run. */
@FunctionalInterface
public interface AlertSink {
  /**
   * Takes the alerts of one tile, never an empty list. Called by several worker threads at once, in
   * no particular tile order. An exception stops the run.
   */
  void accept(List<AlertCandidate> batch);
}
