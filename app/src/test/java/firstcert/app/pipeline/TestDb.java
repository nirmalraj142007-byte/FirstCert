package firstcert.app.pipeline;

import firstcert.app.config.Config;
import firstcert.app.coord.Lease;
import firstcert.app.coord.LeaseRepository;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Kind;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.results.RunInfo;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One real PostgreSQL 17 for all integration tests; every test uses jobs of its own. */
public final class TestDb {
  // Never closed: Testcontainers removes the container when the JVM ends.
  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

  private static final Config CONFIG = start();

  public static final Db DB = open();
  public static final JobStore STORE = new JobStore(DB);
  public static final LeaseRepository LEASES = new LeaseRepository(DB, Duration.ofSeconds(10));
  public static final Provenance PROVENANCE =
      new Provenance(
          PipelineFixtures.INDEX.watchlist(),
          null,
          HexFormat.of().parseHex(PipelineFixtures.SCORER.config().sha256()),
          new RunInfo("run", "local", "test-sha"));

  private TestDb() {}

  /** A new pool on the same database, for tests that close it. */
  public static Db openSeparate() {
    return Db.open(CONFIG, false, Duration.ofSeconds(1));
  }

  /** As the command line opens it. */
  public static Db openForHeartbeats() {
    return Db.openForHeartbeats(CONFIG);
  }

  /** Stands between the clients that are opened with it and this database. */
  public static DbProxy proxy() {
    try {
      return new DbProxy(POSTGRES.getHost(), POSTGRES.getMappedPort(5432));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static Db openVia(DbProxy proxy) {
    return Db.open(via(proxy, ""), false);
  }

  /** With a shorter wait for answers; the address overrides what {@link Db} sets. */
  public static Db openVia(DbProxy proxy, Duration socketTimeout) {
    return Db.open(via(proxy, "&socketTimeout=" + socketTimeout.toSeconds()), false);
  }

  public static Db openForHeartbeatsVia(DbProxy proxy) {
    return Db.openForHeartbeats(via(proxy, ""));
  }

  private static Config via(DbProxy proxy, String parameters) {
    return config(
        "jdbc:postgresql://localhost:"
            + proxy.port()
            + "/"
            + POSTGRES.getDatabaseName()
            + "?prepareThreshold=0"
            + parameters);
  }

  private static Config start() {
    POSTGRES.start();
    return config(POSTGRES.getJdbcUrl());
  }

  private static Config config(String url) {
    return Config.fromEnv(
        Map.of(
            "FC_DB_URL", url,
            "FC_DB_USER", POSTGRES.getUsername(),
            "FC_DB_PASSWORD", POSTGRES.getPassword()));
  }

  private static Db open() {
    Db.open(CONFIG, true).close();
    return Db.open(CONFIG, true); // migrating twice must be harmless
  }

  /** Migrates a schema of its own up to a version, for tests of what a migration does to data. */
  public static void migrate(String schema, String version) {
    Flyway.configure()
        .dataSource(CONFIG.dbUrl(), CONFIG.dbUser(), CONFIG.dbPassword())
        .schemas(schema)
        .target(version)
        .load()
        .migrate();
  }

  public static long newJob() {
    return STORE.createJob(Kind.REPLAY, PROVENANCE);
  }

  /** A unit without an expiry for these tiles of the fixture log. */
  public static Lease unit(long job, long fromTile, long toTile) {
    return LEASES.openLocal(job, STORE.logId(PipelineFixtures.LOG), fromTile * 256, toTile * 256);
  }

  public static void execute(String sql) {
    DB.transaction(c -> {
      try (PreparedStatement s = c.prepareStatement(sql)) {
        return s.execute();
      }
    });
  }

  /** The rows of a query, with the columns as text separated by blanks. */
  public static List<String> query(String sql, Object... args) {
    return DB.transaction(c -> {
      try (PreparedStatement s = c.prepareStatement(sql)) {
        for (int i = 0; i < args.length; i++) {
          s.setObject(i + 1, args[i]);
        }
        List<String> rows = new ArrayList<>();
        try (ResultSet r = s.executeQuery()) {
          while (r.next()) {
            List<String> columns = new ArrayList<>();
            for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
              columns.add(String.valueOf(r.getString(i)));
            }
            rows.add(String.join(" ", columns));
          }
        }
        return rows;
      }
    });
  }

  public static long number(String sql, Object... args) {
    return Long.parseLong(query(sql, args).getFirst());
  }

  public static long alerts(long job) {
    return number("SELECT count(*) FROM alerts WHERE job_id = ?", job);
  }

  public static long doneUpto(Lease unit) {
    return number("SELECT done_upto FROM work_units WHERE unit_id = ?", unit.unitId());
  }
}
