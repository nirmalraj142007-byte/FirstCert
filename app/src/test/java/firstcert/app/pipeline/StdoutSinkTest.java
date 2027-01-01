package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.core.match.Match;
import firstcert.core.match.MatchType;
import firstcert.core.watchlist.Watchlist;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class StdoutSinkTest {
  @Test
  void writesOneSortedJsonLinePerAlert() {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    new StdoutSink(new PrintStream(buf, false, StandardCharsets.UTF_8), watchlist())
        .accept(tile(alert(7, "b.com"), alert(7, "a.com"), alert(3, "c.com")));
    String brand = watchlist().brands().get(0).label();
    assertEquals(
        line(3, "c.com", brand) + line(7, "a.com", brand) + line(7, "b.com", brand),
        buf.toString(StandardCharsets.UTF_8));
  }

  @Test
  void anAlertWithoutABrandHasNoMatch() {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    new StdoutSink(new PrintStream(buf, false, StandardCharsets.UTF_8), watchlist())
        .accept(
            tile(new AlertCandidate("log", 7, new byte[] {1}, 9, "a.b", "a.b", "a.b", null, 2)));
    assertEquals(
        "{'log':'log','entry_index':7,'leaf_hash':'01','ct_time_millis':9,'name':'a.b',"
                .replace('\'', '"')
            + "'registrable':'a.b','brand':null,'score':2.0}\n".replace('\'', '"'),
        buf.toString(StandardCharsets.UTF_8));
  }

  @Test
  void aClosedPipeIsAnError() {
    OutputStream closed =
        new OutputStream() {
          @Override
          public void write(int b) throws IOException {
            throw new IOException("Broken pipe");
          }
        };
    StdoutSink sink =
        new StdoutSink(new PrintStream(closed, true, StandardCharsets.UTF_8), watchlist());
    assertThrows(IllegalStateException.class, () -> sink.accept(tile(alert(1, "a.com"))));
  }

  private static Watchlist watchlist() {
    return PipelineFixtures.INDEX.watchlist();
  }

  private static AlertCandidate alert(long entry, String name) {
    return new AlertCandidate(
        "log", entry, new byte[] {1, (byte) 0xAB}, 99, name, name, name, match(), 0.55);
  }

  private static TileResult tile(AlertCandidate... alerts) {
    return new TileResult("log", 0, 256, List.of(alerts), List.of(), 0, null);
  }

  private static Match match() {
    return new Match(0, 0, 2, 8, MatchType.EXACT, 0);
  }

  private static String line(long entry, String name, String brand) {
    return ("{'log':'log','entry_index':"
            + entry
            + ",'leaf_hash':'01ab','ct_time_millis':99,"
            + "'name':'"
            + name
            + "','registrable':'"
            + name
            + "','type':'EXACT','brand':'"
            + brand
            + "','label_index':0,'start':2,'end':8,'distance':0,'score':0.55}\n")
        .replace('\'', '"');
  }
}
