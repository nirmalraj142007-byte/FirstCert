package firstcert.app.coord;

import firstcert.app.db.Db;
import firstcert.app.db.JobResults;
import firstcert.app.db.JobResults.Digest;
import firstcert.app.db.JobStore;
import firstcert.ct.LogFiles;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.MerkleVerifier;
import firstcert.ct.TileClient;
import firstcert.ct.VerifiedCheckpoint;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Checks whether a job has read its part of the logs completely (R11, R17).
 *
 * <p>Every commit has stored the Merkle root of each tile, made from the entries that were really
 * processed. The audit proves each of these with the log's hash tiles and its signed checkpoint, so
 * it needs no data tile. What it does not say is whether the matching was right, or whether the log
 * has every certificate there is.
 */
public final class Auditor {
  /** More would not help anybody; the numbers count all of them. */
  private static final int MAX_PROBLEMS = 20;

  private static final int FETCH_SIZE = 1_000;

  private final Db db;
  private final JobStore store;
  private final LogFiles files;

  /**
   * @param files where checkpoints and hash tiles are read; they need not be trusted
   */
  public Auditor(Db db, LogFiles files) {
    this.db = db;
    this.store = new JobStore(db);
    this.files = files;
  }

  /** The checkpoint that the tiles of one log were proven with. */
  public record Proof(String log, long from, long to, VerifiedCheckpoint checkpoint) {}

  /** The tiles of a job, or of a unit; each is counted once. */
  public static final class Tiles {
    private long proven;
    private long wrong;
    private long withoutRoot;
    private long notAvailable;

    /** In the signed tree, as they were processed. */
    public long proven() {
      return proven;
    }

    /** Processed, but with another root than the log's, or not within the checkpoint. */
    public long wrong() {
      return wrong;
    }

    /** Processed with an entry that has no leaf hash, so that there is no root to compare. */
    public long withoutRoot() {
      return withoutRoot;
    }

    /** Processed before roots were stored (V6), or the row is gone. */
    public long notAvailable() {
      return notAvailable;
    }

    public long all() {
      return proven + wrong + withoutRoot + notAvailable;
    }

    private boolean allProven() {
      return proven == all();
    }

    private void add(Tiles t) {
      proven += t.proven;
      wrong += t.wrong;
      withoutRoot += t.withoutRoot;
      notAvailable += t.notAvailable;
    }
  }

  /**
   * The result.
   *
   * @param gaps units that are not finished or do not account for each entry, and places where one
   *     unit does not begin at the end of the one before it
   * @param duplicates alerts beyond one for each key
   * @param rootOkUnits units that are finished and whose tiles are all proven
   * @param problems the first ones, for people
   */
  public record Report(
      long jobId,
      List<Proof> proofs,
      long units,
      long gaps,
      long duplicates,
      long rootOkUnits,
      Tiles tiles,
      Digest digest,
      List<String> problems) {
    public boolean passed() {
      return units > 0 && gaps == 0 && duplicates == 0 && rootOkUnits == units && tiles.allProven();
    }
  }

  private record Unit(
      long id, short logId, long start, long end, long doneUpto, boolean done, boolean counted) {}

  /**
   * Audits a job and stores the verdict on each unit in {@code unit_audits}.
   *
   * @param logs the logs of the job by their database id
   * @throws firstcert.ct.CheckpointInvalidException if a log has not signed its checkpoint
   * @throws firstcert.ct.CtFetchException if a hash tile cannot be read
   */
  public Report audit(long jobId, Map<Short, LogInfo> logs) {
    Map<Short, List<Unit>> byLog = units(jobId);
    List<String> problems = new ArrayList<>();
    List<Proof> proofs = new ArrayList<>();
    Tiles tiles = new Tiles();
    long units = 0;
    long gaps = 0;
    long rootOkUnits = 0;
    for (Map.Entry<Short, List<Unit>> e : byLog.entrySet()) {
      LogInfo log = logs.get(e.getKey());
      if (log == null) {
        throw new IllegalArgumentException("no log " + e.getKey() + " for job " + jobId);
      }
      VerifiedCheckpoint checkpoint = files.checkpoint(log);
      store.saveCheckpoint(e.getKey(), checkpoint);
      MerkleVerifier verifier = new MerkleVerifier(checkpoint, files, log);
      List<Unit> ofLog = e.getValue();
      long expected = ofLog.getFirst().start();
      proofs.add(new Proof(log.name(), expected, ofLog.getLast().end(), checkpoint));
      for (Unit u : ofLog) {
        units++;
        if (u.start() != expected) {
          gaps++;
          problem(problems, "unit " + u.id() + " begins at " + u.start() + ", not " + expected);
        }
        expected = u.end();
        boolean finished = u.done() && u.doneUpto() == u.end();
        if (!finished || !u.counted()) {
          gaps++;
          problem(
              problems,
              "unit "
                  + u.id()
                  + (finished
                      ? ": processed and rejected entries are not together its size"
                      : " is not finished"));
        }
        Tiles own = prove(u, verifier, problems);
        tiles.add(own);
        boolean ok = finished && own.allProven();
        rootOkUnits += ok ? 1 : 0;
        boolean unknown = own.notAvailable > 0 && own.wrong == 0 && own.withoutRoot == 0;
        save(u.id(), checkpoint.treeSize(), unknown ? null : ok);
      }
    }
    return new Report(
        jobId,
        proofs,
        units,
        gaps,
        duplicates(jobId),
        rootOkUnits,
        tiles,
        new JobResults(db).digest(jobId),
        List.copyOf(problems));
  }

  private static void problem(List<String> problems, String text) {
    if (problems.size() < MAX_PROBLEMS) {
      problems.add(text);
    }
  }

  /** The processed tiles of a unit. Those that are still open are a gap, not a wrong root. */
  private Tiles prove(Unit u, MerkleVerifier verifier, List<String> problems) {
    Map<Long, byte @Nullable []> roots = roots(u.id());
    Tiles tiles = new Tiles();
    for (long t = u.start() / TileClient.FULL_WIDTH;
        t < u.doneUpto() / TileClient.FULL_WIDTH;
        t++) {
      if (!roots.containsKey(t)) {
        if (tiles.notAvailable++ == 0) {
          problem(problems, "unit " + u.id() + ": roots not available from tile " + t + " on");
        }
        continue;
      }
      byte[] root = roots.get(t);
      if (root == null) {
        tiles.withoutRoot++;
        problem(problems, "unit " + u.id() + ": tile " + t + " has an entry without a leaf hash");
        continue;
      }
      MerkleVerifier.Result r = verifier.verify(t, root);
      if (r.ok()) {
        tiles.proven++;
      } else {
        tiles.wrong++;
        problem(problems, "unit " + u.id() + ": " + r.reason());
      }
    }
    return tiles;
  }

  /** By log, and in the order of their entries. */
  private Map<Short, List<Unit>> units(long jobId) {
    return db.transaction(c -> {
      Map<Short, List<Unit>> units = new TreeMap<>();
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT u.unit_id, u.log_id, u.start_idx, u.end_idx, u.done_upto, u.state = 'done',
                coalesce(a.processed + a.rejected = u.end_idx - u.start_idx
                  AND a.range_size = u.end_idx - u.start_idx, false)
              FROM work_units u LEFT JOIN unit_audits a USING (unit_id)
              WHERE u.job_id = ? ORDER BY u.log_id, u.start_idx
              """)) {
        s.setLong(1, jobId);
        try (ResultSet r = s.executeQuery()) {
          while (r.next()) {
            Unit u =
                new Unit(
                    r.getLong(1),
                    r.getShort(2),
                    r.getLong(3),
                    r.getLong(4),
                    r.getLong(5),
                    r.getBoolean(6),
                    r.getBoolean(7));
            units.computeIfAbsent(u.logId(), id -> new ArrayList<>()).add(u);
          }
        }
      }
      return units;
    });
  }

  /** The stored roots by tile; null for a tile that has none. */
  private Map<Long, byte @Nullable []> roots(long unitId) {
    return db.transaction(c -> {
      Map<Long, byte @Nullable []> roots = new HashMap<>();
      try (PreparedStatement s =
          c.prepareStatement("SELECT first_tile, roots FROM tile_roots WHERE unit_id = ?")) {
        s.setFetchSize(FETCH_SIZE);
        s.setLong(1, unitId);
        try (ResultSet r = s.executeQuery()) {
          while (r.next()) {
            long tile = r.getLong(1);
            Array array = r.getArray(2);
            for (byte[] root : (byte[][]) array.getArray()) {
              if (roots.containsKey(tile) && !Arrays.equals(roots.get(tile), root)) {
                throw new IllegalStateException(
                    "unit " + unitId + " has two different roots of tile " + tile);
              }
              roots.put(tile++, root);
            }
          }
        }
      }
      return roots;
    });
  }

  private long duplicates(long jobId) {
    return db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              SELECT coalesce(sum(n - 1), 0) FROM (
                SELECT count(*) AS n FROM alerts WHERE job_id = ?
                GROUP BY detector, leaf_hash, brand_id, registrable) k
              """)) {
        s.setLong(1, jobId);
        try (ResultSet r = s.executeQuery()) {
          r.next();
          return r.getLong(1);
        }
      }
    });
  }

  /** Only the verdict: the counts in the same row are written by {@link LeaseRepository#commit}. */
  private void save(long unitId, long checkpointSize, @Nullable Boolean rootOk) {
    db.transaction(c -> {
      try (PreparedStatement s =
          c.prepareStatement(
              """
              UPDATE unit_audits SET checkpoint_size = ?, root_ok = ?, audited_at = now()
              WHERE unit_id = ?
              """)) {
        s.setLong(1, checkpointSize);
        s.setObject(2, rootOk, Types.BOOLEAN);
        s.setLong(3, unitId);
        return s.executeUpdate();
      }
    });
  }
}
