package firstcert.app.api;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import firstcert.app.db.AlertQueries;
import firstcert.app.db.DbException;
import firstcert.core.match.BrandIndex;
import java.io.IOException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code /healthz}: the process answers. {@code /readyz}: the index is loaded and the database
 * answers.
 */
final class HealthHandler implements HttpHandler {
  private static final Logger LOG = LoggerFactory.getLogger(HealthHandler.class);

  /** The hash of an index's watchlist; computing it writes out all brands. */
  private record Hashed(BrandIndex index, String sha) {}

  private final AlertQueries queries;
  private final Supplier<Optional<BrandIndex>> index;
  private volatile @Nullable Hashed hashed;

  HealthHandler(AlertQueries queries, Supplier<Optional<BrandIndex>> index) {
    this.queries = queries;
    this.index = index;
  }

  @Override
  public void handle(HttpExchange x) throws IOException {
    String method = x.getRequestMethod();
    if (!method.equals("GET") && !method.equals("HEAD")) {
      Responses.methodNotAllowed(x, "GET, HEAD");
      return;
    }
    if (x.getRequestURI().getPath().equals("/healthz")) {
      Responses.json(x, 200, Responses.MAPPER.createObjectNode().put("status", "up"));
      return;
    }
    Optional<BrandIndex> loaded = index.get();
    boolean db = databaseAnswers();
    ObjectNode body = Responses.MAPPER.createObjectNode();
    body.put("index_loaded", loaded.isPresent());
    body.put("db", db);
    body.put("watchlist", loaded.map(this::watchlistSha).orElse(null));
    Responses.json(x, loaded.isPresent() && db ? 200 : 503, body);
  }

  private boolean databaseAnswers() {
    try {
      queries.ping();
      return true;
    } catch (DbException e) {
      LOG.warn("not ready: {}", e.getMessage());
      return false;
    }
  }

  private String watchlistSha(BrandIndex current) {
    Hashed known = hashed;
    if (known == null || known.index() != current) {
      known = new Hashed(current, HexFormat.of().formatHex(current.watchlist().sha256()));
      hashed = known;
    }
    return known.sha();
  }
}
