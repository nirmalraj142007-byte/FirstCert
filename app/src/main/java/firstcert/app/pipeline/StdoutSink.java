package firstcert.app.pipeline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.core.match.Match;
import firstcert.core.watchlist.Watchlist;
import java.io.PrintStream;
import java.util.HexFormat;

/** Writes one JSON object per alert and line, sorted within each tile. */
public final class StdoutSink implements AlertSink {
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final PrintStream out;
  private final Watchlist watchlist;

  /**
   * @param watchlist the watchlist of the index, for the brand labels
   */
  public StdoutSink(PrintStream out, Watchlist watchlist) {
    this.out = out;
    this.watchlist = watchlist;
  }

  @Override
  public void accept(TileResult tile) {
    if (tile.alerts().isEmpty()) {
      return;
    }
    StringBuilder lines = new StringBuilder();
    tile.alerts().stream()
        .sorted(AlertCandidate.ORDER)
        .forEach(a -> lines.append(json(a)).append('\n'));
    synchronized (out) {
      out.print(lines);
      // A PrintStream never throws; without this check a closed pipe would look like success.
      if (out.checkError()) {
        throw new IllegalStateException("cannot write to the output stream");
      }
    }
  }

  private String json(AlertCandidate a) {
    ObjectNode o = MAPPER.createObjectNode();
    o.put("log", a.log());
    o.put("entry_index", a.entryIndex());
    o.put("leaf_hash", HexFormat.of().formatHex(a.leafHash()));
    o.put("ct_time_millis", a.ctTimeMillis());
    o.put("name", a.name());
    o.put("registrable", a.registrable());
    Match match = a.match();
    if (match == null) {
      o.putNull("brand");
    } else {
      o.put("type", match.type().name());
      o.put("brand", watchlist.brands().get(match.brandId()).label());
      o.put("label_index", match.labelIndex());
      o.put("start", match.start());
      o.put("end", match.end());
      o.put("distance", match.distance());
    }
    o.put("score", (float) a.score()); // as precise as in the database
    try {
      return MAPPER.writeValueAsString(o);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("cannot write an alert as JSON", e);
    }
  }
}
