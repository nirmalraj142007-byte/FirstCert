package firstcert.app.api;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import firstcert.app.api.Params.BadParameter;
import firstcert.app.db.AlertQueries;
import firstcert.app.db.AlertQueries.AlertRow;
import firstcert.app.db.AlertQueries.DayJob;
import firstcert.app.db.AlertQueries.Placed;
import firstcert.app.db.AlertQueries.Ranking;
import firstcert.app.db.AlertQueries.RankingKey;
import firstcert.app.db.DbException;
import firstcert.app.detect.Detectors;
import firstcert.app.eval.DomainRanking.Place;
import firstcert.core.match.MatchType;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.LocalDate;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * {@code GET /api/alerts?day=YYYY-MM-DD}: the first {@code k} registrable domains of a detector for
 * one UTC day, each with its best alert, in the order of the evaluation (docs/eval_rules.md).
 * {@code own=true} ranks without domains below hosting services. {@code brand} and {@code
 * match_type} choose among these places and change none. {@code next_cursor} leads to the next page
 * of the same job.
 *
 * <p>{@code GET /api/alerts/<id>}: one stored alert.
 */
final class AlertsHandler implements HttpHandler {
  static final String PATH = "/api/alerts";

  /** The places a day of the main measure. */
  static final int MAX_K = 2_000;

  private static final int DEFAULT_K = 500;
  private static final int DEFAULT_LIMIT = 50;
  private static final int MAX_LIMIT = 200;
  private static final int MAX_BRAND = 64;

  /** A full one has about 2 MB. Enough for four detectors on six days. */
  private static final int RANKINGS = 24;

  private static final Set<String> PARAMETERS =
      Set.of("day", "detector", "k", "own", "brand", "match_type", "cursor", "limit");
  private static final String NO_TYPE = "none";
  private static final Pattern ID = Pattern.compile(PATH + "/([0-9]{1,18})");

  private record Request(
      LocalDate day,
      short detector,
      int k,
      boolean own,
      @Nullable String brand,
      @Nullable String matchType,
      @Nullable Cursor cursor,
      int limit) {
    static Request parse(Params p) {
      LocalDate day = p.day("day");
      if (day == null) {
        throw new BadParameter("day");
      }
      String detector =
          Objects.requireNonNullElse(
              p.oneOf("detector", Detectors.NAMES.keySet()), Detectors.FIRSTCERT);
      String brand = p.text("brand");
      if (brand != null && (brand.isEmpty() || brand.length() > MAX_BRAND)) {
        throw new BadParameter("brand");
      }
      String cursor = p.text("cursor");
      return new Request(
          day,
          Objects.requireNonNull(Detectors.NAMES.get(detector)),
          p.number("k", DEFAULT_K, MAX_K),
          "true".equals(p.oneOf("own", Set.of("true", "false"))),
          brand,
          p.oneOf("match_type", Set.of("exact", "typo", "approx", NO_TYPE)),
          cursor == null ? null : Cursor.parse(cursor),
          p.number("limit", DEFAULT_LIMIT, MAX_LIMIT));
    }

    boolean wants(AlertRow a) {
      MatchType type = a.matchType();
      String name = type == null ? NO_TYPE : type.name().toLowerCase(Locale.ROOT);
      return (brand == null || brand.equals(a.brand()))
          && (matchType == null || matchType.equals(name));
    }
  }

  /** The last place of a page, and the job, so that a newer one cannot mix two rankings. */
  private record Cursor(long job, Place last) {
    private static final int HASH_BYTES = 32;
    private static final int BYTES = Long.BYTES + Float.BYTES + HASH_BYTES;

    static Cursor parse(String text) {
      try {
        ByteBuffer b = ByteBuffer.wrap(Base64.getUrlDecoder().decode(text));
        if (b.remaining() == BYTES) {
          long job = b.getLong();
          float score = b.getFloat();
          byte[] hash = new byte[HASH_BYTES];
          b.get(hash);
          if (job >= 0 && !Float.isNaN(score)) {
            return new Cursor(job, new Place(score, HexFormat.of().formatHex(hash)));
          }
        }
      } catch (IllegalArgumentException e) {
        throw new BadParameter("cursor");
      }
      throw new BadParameter("cursor");
    }

    String text() {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(
              ByteBuffer.allocate(BYTES)
                  .putLong(job)
                  .putFloat(last.score())
                  .put(HexFormat.of().parseHex(last.hash()))
                  .array());
    }
  }

  private final AlertQueries queries;
  private final Cached<LocalDate, List<DayJob>> jobs;
  private final Cached<RankingKey, Ranking> rankings;

  AlertsHandler(AlertQueries queries) {
    this.queries = queries;
    this.jobs = new Cached<>(256, day -> queries.jobs(day, day), j -> false);
    this.rankings = new Cached<>(RANKINGS, r -> queries.ranking(r, MAX_K), Ranking::finished);
  }

  @Override
  public void handle(HttpExchange x) throws IOException {
    if (!x.getRequestMethod().equals("GET")) {
      Responses.methodNotAllowed(x, "GET");
      return;
    }
    try {
      if (x.getRequestURI().getPath().equals(PATH)) {
        Responses.json(x, 200, page(Request.parse(new Params(x, PARAMETERS))));
        return;
      }
      new Params(x, Set.of());
      Matcher id = ID.matcher(x.getRequestURI().getPath());
      Optional<AlertRow> alert =
          id.matches() ? queries.byId(Long.parseLong(id.group(1))) : Optional.empty();
      if (alert.isPresent()) {
        Responses.json(x, 200, write(Responses.MAPPER.createObjectNode(), alert.get()));
      } else {
        Responses.error(x, 404, "not_found");
      }
    } catch (BadParameter e) {
      e.answer(x);
    } catch (DbException e) {
      Responses.databaseUnavailable(x, e);
    }
  }

  private ObjectNode page(Request q) {
    ObjectNode body = Responses.MAPPER.createObjectNode();
    ArrayNode items = body.putArray("items");
    body.putNull("next_cursor");
    Cursor after = q.cursor();
    Optional<Long> job =
        after != null
            ? Optional.of(after.job())
            : jobs.get(q.day()).stream()
                .filter(j -> j.detector() == q.detector())
                .map(DayJob::job)
                .findFirst();
    if (job.isEmpty()) {
      return body;
    }
    Ranking ranking = rankings.get(new RankingKey(q.day(), q.detector(), job.get()));
    List<Placed> wanted =
        (q.own() ? ranking.own() : ranking.all())
            .stream()
                .limit(q.k())
                .filter(p -> q.wants(p.alert()))
                .filter(p -> after == null || p.key().compareTo(after.last()) > 0)
                .limit(q.limit() + 1L)
                .toList();
    List<Placed> page = wanted.subList(0, Math.min(q.limit(), wanted.size()));
    for (Placed p : page) {
      write(items.addObject().put("place", p.place()), p.alert());
    }
    if (wanted.size() > page.size()) {
      body.put("next_cursor", new Cursor(job.get(), page.getLast().key()).text());
    }
    return body;
  }

  private static ObjectNode write(ObjectNode o, AlertRow a) {
    o.put("id", a.id());
    o.put("detector", Detectors.nameOf(a.detector()));
    o.put("leaf_hash", HexFormat.of().formatHex(a.leafHash()));
    o.put("log", a.log());
    o.put("entry_idx", a.entryIndex());
    o.put("ct_time", a.ctTime() == null ? null : a.ctTime().toString());
    o.put("name", a.name());
    o.put("skeleton", a.skeleton());
    o.put("registrable", a.registrable());
    o.put("brand", a.brand());
    MatchType type = a.matchType();
    if (type == null) {
      o.putNull("match_type").putNull("span");
    } else {
      o.put("match_type", type.name());
      o.putArray("span").add(a.spanStart()).add(a.spanEnd());
    }
    return o.put("score", a.score());
  }
}
