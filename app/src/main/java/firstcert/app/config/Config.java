package firstcert.app.config;

import firstcert.app.coord.UnitScope;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Process configuration, read only from FC_* environment variables.
 *
 * @param logBaseUrl where workers and replays read tiles, as {@code <url><log name>/tile/...}; null
 *     for the logs themselves
 * @param resultsDir the published results (not the raw ones) that the API serves
 * @param rateAllowlist address ranges without a rate limit in the API, as 10.0.0.0/8,192.0.2.1/32
 * @param maxUnits units that a worker processes at the same time
 * @param heapLogSeconds how often a worker logs its heap; 0 for never
 */
public record Config(
    String env,
    String dbUrl,
    String dbUser,
    String dbPassword,
    int httpPort,
    @Nullable URI logBaseUrl,
    String workerId,
    int leaseSeconds,
    int heartbeatSeconds,
    int maxFetchPerLog,
    int maxUnits,
    int heapLogSeconds,
    UnitScope.Kind scope,
    String indexDir,
    String webDir,
    String resultsDir,
    String rateAllowlist,
    String gitSha) {

  /** Builds a Config from the given environment map; invalid values name the variable. */
  public static Config fromEnv(Map<String, String> env) {
    String envName = str(env, "FC_ENV", "local");
    if (!envName.equals("local") && !envName.equals("aws")) {
      throw new IllegalArgumentException("FC_ENV must be 'local' or 'aws', got: " + envName);
    }
    return new Config(
        envName,
        str(env, "FC_DB_URL", "jdbc:postgresql://localhost:5432/firstcert"),
        str(env, "FC_DB_USER", "firstcert"),
        str(env, "FC_DB_PASSWORD", ""),
        integer(env, "FC_HTTP_PORT", 8080, 1, 65535),
        baseUrl(str(env, "FC_LOG_BASE_URL", "")),
        str(env, "FC_WORKER_ID", hostname()),
        integer(env, "FC_LEASE_SECONDS", 10, 1, Integer.MAX_VALUE),
        integer(env, "FC_HEARTBEAT_SECONDS", 3, 1, Integer.MAX_VALUE),
        integer(env, "FC_MAX_FETCH_PER_LOG", 8, 1, Integer.MAX_VALUE),
        integer(env, "FC_MAX_UNITS", 4, 1, 16),
        integer(env, "FC_HEAP_LOG_SECONDS", 0, 0, 3600),
        scope(str(env, "FC_SCOPE", "structured")),
        str(env, "FC_INDEX_DIR", "build/index"),
        str(env, "FC_WEB_DIR", "web/dist"),
        str(env, "FC_RESULTS_DIR", "results"),
        str(env, "FC_RATE_ALLOWLIST", ""),
        str(env, "FC_GIT_SHA", ""));
  }

  private static String str(Map<String, String> env, String name, String fallback) {
    String value = env.get(name);
    return value == null || value.isBlank() ? fallback : value;
  }

  private static int integer(Map<String, String> env, String name, int fallback, int min, int max) {
    String value = env.get(name);
    if (value == null || value.isBlank()) {
      return fallback;
    }
    int parsed;
    try {
      parsed = Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(name + " must be an integer, got: " + value, e);
    }
    if (parsed < min || parsed > max) {
      throw new IllegalArgumentException(name + " must be in [" + min + ", " + max + "]");
    }
    return parsed;
  }

  private static @Nullable URI baseUrl(String value) {
    if (value.isEmpty()) {
      return null;
    }
    if (!value.matches("https?://[^/]+/(.*/)?")) {
      throw new IllegalArgumentException(
          "FC_LOG_BASE_URL must be an http URL that ends with a slash, got: " + value);
    }
    return URI.create(value);
  }

  private static UnitScope.Kind scope(String value) {
    return switch (value) {
      case "structured" -> UnitScope.Kind.STRUCTURED;
      case "executor" -> UnitScope.Kind.EXECUTOR;
      default ->
          throw new IllegalArgumentException(
              "FC_SCOPE must be 'structured' or 'executor', got: " + value);
    };
  }

  private static String hostname() {
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (UnknownHostException e) {
      return "unknown-host";
    }
  }

  @Override
  public String toString() {
    return "Config[env="
        + env
        + ", dbUrl="
        + dbUrl
        + ", dbUser="
        + dbUser
        + ", dbPassword=<redacted>"
        + ", httpPort="
        + httpPort
        + ", logBaseUrl="
        + logBaseUrl
        + ", workerId="
        + workerId
        + ", leaseSeconds="
        + leaseSeconds
        + ", heartbeatSeconds="
        + heartbeatSeconds
        + ", maxFetchPerLog="
        + maxFetchPerLog
        + ", maxUnits="
        + maxUnits
        + ", heapLogSeconds="
        + heapLogSeconds
        + ", scope="
        + scope
        + ", indexDir="
        + indexDir
        + ", webDir="
        + webDir
        + ", resultsDir="
        + resultsDir
        + ", rateAllowlist="
        + rateAllowlist
        + ", gitSha="
        + gitSha
        + "]";
  }
}
