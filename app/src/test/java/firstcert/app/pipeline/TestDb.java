package firstcert.app.pipeline;

import firstcert.app.config.Config;
import firstcert.app.db.Db;
import firstcert.app.db.JobStore;
import firstcert.app.db.JobStore.Kind;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.db.WorkUnit;
import firstcert.app.results.RunInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One real PostgreSQL 17 for all integration tests; every test uses jobs of its own. */
final class TestDb {
  // Never closed: Testcontainers removes the container when the JVM ends.
  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

  static final Db DB = open();
  static final JobStore STORE = new JobStore(DB);
  static final Provenance PROVENANCE =
      new Provenance(
          PipelineFixtures.INDEX.watchlist(), null, new RunInfo("run", "local", "test-sha"));

  private TestDb() {}

  private static Db open() {
    POSTGRES.start();
    Config config =
        Config.fromEnv(
            Map.of(
                "FC_DB_URL", POSTGRES.getJdbcUrl(),
                "FC_DB_USER", POSTGRES.getUsername(),
                "FC_DB_PASSWORD", POSTGRES.getPassword()));
    Db.open(config, true).close();
    return Db.open(config, true); // migrating twice must be harmless
  }

  static long newJob() {
    return STORE.createJob(Kind.REPLAY, PROVENANCE);
  }

  /** The unit of a job for these tiles of the fixture log. */
  static WorkUnit unit(long job, long fromTile, long toTile) {
    return STORE.openUnit(job, STORE.logId(PipelineFixtures.LOG), fromTile * 256, toTile * 256);
  }

  static void execute(String sql) {
    DB.transaction(c -> {
      try (PreparedStatement s = c.prepareStatement(sql)) {
        return s.execute();
      }
    });
  }

  /** The rows of a query, with the columns as text separated by blanks. */
  static List<String> query(String sql, Object... args) {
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

  static long number(String sql, Object... args) {
    return Long.parseLong(query(sql, args).getFirst());
  }

  static long alerts(long job) {
    return number("SELECT count(*) FROM alerts WHERE job_id = ?", job);
  }

  static long doneUpto(WorkUnit unit) {
    return number("SELECT done_upto FROM work_units WHERE unit_id = ?", unit.unitId());
  }
}
