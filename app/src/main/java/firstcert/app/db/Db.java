package firstcert.app.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import firstcert.app.config.Config;
import firstcert.app.db.DbException.Reason;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import org.flywaydb.core.Flyway;

/** The PostgreSQL connection pool. Thread-safe. */
public final class Db implements AutoCloseable {
  private static final int MAX_CONNECTIONS = 10;
  private static final Duration DEFAULT_WAIT = Duration.ofSeconds(30);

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
    HikariConfig h = new HikariConfig();
    h.setPoolName("firstcert");
    h.setJdbcUrl(c.dbUrl());
    h.setUsername(c.dbUser());
    h.setPassword(c.dbPassword());
    h.setMaximumPoolSize(MAX_CONNECTIONS);
    h.setConnectionTimeout(connectionWait.toMillis());
    h.addDataSourceProperty("reWriteBatchedInserts", "true");
    HikariDataSource pool = null;
    try {
      pool = new HikariDataSource(h);
      if (migrate) {
        Flyway.configure().dataSource(pool).load().migrate();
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
   * @throws DbException if a statement or the commit fails
   */
  public <T> T transaction(Work<T> work) {
    try (Connection c = pool.getConnection()) {
      c.setAutoCommit(false);
      try {
        T result = work.run(c);
        c.commit();
        return result;
      } catch (Throwable t) {
        rollback(c, t);
        throw t;
      }
    } catch (SQLException e) {
      throw new DbException(Reason.TRANSACTION_FAILED, "SQL state " + e.getSQLState(), e);
    }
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
