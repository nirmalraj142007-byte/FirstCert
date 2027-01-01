package firstcert.app.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import firstcert.app.config.Config;
import firstcert.app.db.DbException.Reason;
import firstcert.app.pipeline.RetryPolicy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import org.flywaydb.core.Flyway;

/** The PostgreSQL connection pool. Thread-safe. */
public final class Db implements AutoCloseable {
  private static final int MAX_CONNECTIONS = 10;
  private static final Duration DEFAULT_WAIT = Duration.ofSeconds(30);

  private static final Duration HEARTBEAT_WAIT = Duration.ofSeconds(2);

  /** Longer than the query timeout, which ends a slow statement without breaking the connection. */
  private static final String HEARTBEAT_SOCKET_SECONDS = "3";

  /**
   * How long to wait for any answer of the database. Longer than every query timeout (30 s at most,
   * in commits), which ends a slow statement without breaking the connection.
   */
  private static final int SOCKET_SECONDS = 60;

  /**
   * The server looks after a client that it has not heard of for 30 s, and gives it up 30 s later.
   * Otherwise a transaction whose COMMIT got lost would hold its locks for two hours.
   */
  private static final String SERVER_KEEPALIVE =
      "-c tcp_keepalives_idle=30 -c tcp_keepalives_interval=10 -c tcp_keepalives_count=3";

  private static final Map<String, String> KEEPALIVE =
      Map.of("tcpKeepAlive", "true", "options", SERVER_KEEPALIVE);

  private static final RetryPolicy RETRIES = RetryPolicy.forDatabase();

  private final HikariDataSource pool;

  private Db(HikariDataSource pool) {
    this.pool = pool;
  }

  /**
   * Connects to the database of the configuration.
   *
   * @param migrate whether to bring the schema up to date first
   * @throws DbException if there is no connection or a migration fails
   */
  public static Db open(Config c, boolean migrate) {
    return open(c, migrate, DEFAULT_WAIT);
  }

  /**
   * Like {@link #open(Config, boolean)}, for callers that must not wait long for a connection.
   *
   * @param connectionWait how long a transaction waits for a connection before it fails
   */
  public static Db open(Config c, boolean migrate, Duration connectionWait) {
    HikariConfig h = settings(c, "firstcert", MAX_CONNECTIONS, connectionWait);
    h.addDataSourceProperty("reWriteBatchedInserts", "true");
    h.addDataSourceProperty("socketTimeout", String.valueOf(SOCKET_SECONDS));
    return open(c, h, migrate);
  }

  /**
   * One connection of its own for heartbeats, so that other transactions cannot hold them up. It
   * never waits long, not even for a network that has gone silent.
   */
  public static Db openForHeartbeats(Config c) {
    HikariConfig h = settings(c, "firstcert-heartbeats", 1, HEARTBEAT_WAIT);
    h.setValidationTimeout(HEARTBEAT_WAIT.toMillis() / 2);
    h.addDataSourceProperty("connectTimeout", HEARTBEAT_SOCKET_SECONDS);
    h.addDataSourceProperty("socketTimeout", HEARTBEAT_SOCKET_SECONDS);
    return open(c, h, false);
  }

  private static HikariConfig settings(Config c, String pool, int connections, Duration wait) {
    HikariConfig h = new HikariConfig();
    h.setPoolName(pool);
    h.setJdbcUrl(c.dbUrl());
    h.setUsername(c.dbUser());
    h.setPassword(c.dbPassword());
    h.setMaximumPoolSize(connections);
    h.setConnectionTimeout(wait.toMillis());
    KEEPALIVE.forEach(h::addDataSourceProperty);
    return h;
  }

  private static Db open(Config c, HikariConfig h, boolean migrate) {
    HikariDataSource pool = null;
    try {
      pool = new HikariDataSource(h);
      if (migrate) {
        // On connections of its own: a migration may take longer than the pool waits for an answer.
        Flyway.configure()
            .dataSource(c.dbUrl(), c.dbUser(), c.dbPassword())
            .jdbcProperties(KEEPALIVE)
            .load()
            .migrate();
      }
      return new Db(pool);
    } catch (RuntimeException e) {
      if (pool != null) {
        pool.close();
      }
      // Without the query part, which may hold a password.
      throw new DbException(Reason.CANNOT_OPEN, c.dbUrl().replaceFirst("\\?.*", ""), e);
    }
  }

  /** Statements that belong together. */
  @FunctionalInterface
  public interface Work<T> {
    T run(Connection c) throws SQLException;
  }

  /**
   * Runs the work in one transaction and commits it. Any exception rolls everything back.
   *
   * @throws DbException if a statement fails, or with {@link Reason#COMMIT_UNKNOWN} the commit
   */
  public <T> T transaction(Work<T> work) {
    boolean committing = false;
    try (Connection c = pool.getConnection()) {
      c.setAutoCommit(false);
      try {
        T result = work.run(c);
        committing = true;
        c.commit();
        return result;
      } catch (Throwable t) {
        rollback(c, t);
        throw t;
      }
    } catch (SQLException e) {
      throw new DbException(
          committing ? Reason.COMMIT_UNKNOWN : Reason.TRANSACTION_FAILED,
          "SQL state " + e.getSQLState(),
          e);
    }
  }

  /**
   * {@link #transaction}, again and again while the database is away for a short time (see {@link
   * DbErrors} and {@link RetryPolicy}).
   *
   * @param work may be stored more than once, so a repetition must do no harm
   */
  public <T> T retrying(Work<T> work) {
    return RETRIES.call(() -> transaction(work), DbErrors::isTransient);
  }

  private static void rollback(Connection c, Throwable cause) {
    try {
      c.rollback();
    } catch (SQLException e) {
      cause.addSuppressed(e);
    }
  }

  @Override
  public void close() {
    pool.close();
  }
}
