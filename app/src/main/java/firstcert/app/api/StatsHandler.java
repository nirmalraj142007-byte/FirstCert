package firstcert.app.api;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import firstcert.app.api.Params.BadParameter;
import firstcert.app.db.AlertQueries;
import firstcert.app.db.AlertQueries.DayCount;
import firstcert.app.db.AlertQueries.DayJob;
import firstcert.app.db.DbException;
import firstcert.app.detect.Detectors;
import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * {@code GET /api/stats?from=YYYY-MM-DD&to=YYYY-MM-DD}: how many alerts each detector has for each
 * day, at most 31 days and by default the last 31: the stored rows, the different domains among
 * them, and how many domains are left after the cut of the main measure.
 */
final class StatsHandler implements HttpHandler {
  private static final int MAX_DAYS = 31;

  private record Days(LocalDate from, LocalDate to) {}

  private final Cached<Days, List<DayJob>> jobs;
  private final Cached<DayJob, DayCount> counts;
  private final Clock clock;

  StatsHandler(AlertQueries queries, Clock clock) {
    this.jobs = new Cached<>(64, d -> queries.jobs(d.from(), d.to()), j -> false);
    // The key says whether the job was finished, and then its counts stay. 31 days have up to 124.
    this.counts = new Cached<>(1_000, queries::count, DayCount::finished);
    this.clock = clock;
  }

  @Override
  public void handle(HttpExchange x) throws IOException {
    if (!x.getRequestMethod().equals("GET")) {
      Responses.methodNotAllowed(x, "GET");
      return;
    }
    List<DayCount> found;
    try {
      found =
          jobs.get(days(new Params(x, Set.of("from", "to")))).stream().map(counts::get).toList();
    } catch (BadParameter e) {
      e.answer(x);
      return;
    } catch (DbException e) {
      Responses.databaseUnavailable(x, e);
      return;
    }
    ObjectNode body = Responses.MAPPER.createObjectNode().put("k", AlertsHandler.MAX_K);
    ArrayNode items = body.putArray("items");
    for (DayCount c : found) {
      items
          .addObject()
          .put("day", c.day().toString())
          .put("detector", Detectors.nameOf(c.detector()))
          .put("job", c.job())
          .put("rows", c.rows())
          .put("domains", c.domains())
          .put("domains_after_cut", Math.min(c.domains(), AlertsHandler.MAX_K));
    }
    Responses.json(x, 200, body);
  }

  private Days days(Params p) {
    LocalDate to = p.day("to");
    LocalDate from = p.day("from");
    if (to == null) {
      to = from == null ? LocalDate.now(clock) : from.plusDays(MAX_DAYS - 1L);
    }
    if (from == null) {
      from = to.minusDays(MAX_DAYS - 1L);
    }
    if (from.isAfter(to) || from.plusDays(MAX_DAYS - 1L).isBefore(to)) {
      throw new BadParameter("from");
    }
    return new Days(from, to);
  }
}
