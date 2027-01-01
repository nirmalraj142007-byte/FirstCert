package firstcert.app.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Serves the files of one directory below a URL path; nothing outside the directory is readable.
 * For the web app, a path without a file extension that is no file gets {@code index.html}, so that
 * client routes survive a reload.
 */
final class StaticFiles implements HttpHandler {
  private static final String INDEX = "index.html";
  private static final String ASSET_CACHE = "public, max-age=31536000, immutable";
  private static final String PAGE_CACHE = "no-cache";

  private static final Map<String, String> TYPES =
      Map.of(
          "html", "text/html; charset=utf-8",
          "js", "text/javascript; charset=utf-8",
          "css", "text/css; charset=utf-8",
          "json", "application/json; charset=utf-8",
          "map", "application/json; charset=utf-8",
          "txt", "text/plain; charset=utf-8",
          "svg", "image/svg+xml",
          "png", "image/png",
          "ico", "image/x-icon",
          "woff2", "font/woff2");

  private final Path root;
  private final String prefix;
  private final boolean clientRoutes;

  private StaticFiles(Path dir, String prefix, boolean clientRoutes) {
    this.root = dir.toAbsolutePath().normalize();
    this.prefix = prefix;
    this.clientRoutes = clientRoutes;
  }

  /** The built web app. */
  static StaticFiles webApp(Path dir) {
    return new StaticFiles(dir, "/", true);
  }

  /** Plain files under {@code prefix}, which ends with a slash. */
  static StaticFiles files(Path dir, String prefix) {
    return new StaticFiles(dir, prefix, false);
  }

  @Override
  public void handle(HttpExchange x) throws IOException {
    String method = x.getRequestMethod();
    if (!method.equals("GET") && !method.equals("HEAD")) {
      Responses.methodNotAllowed(x, "GET, HEAD");
      return;
    }
    String path = x.getRequestURI().getPath();
    Path wanted = resolve(path);
    if (wanted == null) {
      Responses.error(x, 404, "not_found");
      return;
    }
    Path file = regularFile(wanted);
    if (file == null && clientRoutes && !hasExtension(path)) {
      file = regularFile(root.resolve(INDEX));
    }
    if (file == null) {
      Responses.error(x, 404, "not_found");
      return;
    }
    String name = String.valueOf(file.getFileName());
    String type =
        TYPES.getOrDefault(
            name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT),
            "application/octet-stream");
    boolean asset = wanted.startsWith(root.resolve("assets")) && !name.equals(INDEX);
    Responses.send(x, 200, type, asset ? ASSET_CACHE : PAGE_CACHE, Files.readAllBytes(file));
  }

  /** The file the path names, or null if the path leads outside the directory. */
  private @Nullable Path resolve(String path) {
    if (!path.startsWith(prefix)) {
      return null;
    }
    try {
      Path resolved = root.resolve(path.substring(prefix.length())).normalize();
      return resolved.startsWith(root) ? resolved : null;
    } catch (InvalidPathException e) {
      return null;
    }
  }

  /** The file if it exists and, with links followed, is still inside the directory. */
  private @Nullable Path regularFile(Path file) throws IOException {
    if (!Files.isRegularFile(file) || !file.toRealPath().startsWith(root.toRealPath())) {
      return null;
    }
    return file;
  }

  private static boolean hasExtension(String path) {
    return path.substring(path.lastIndexOf('/') + 1).indexOf('.') >= 0;
  }
}
