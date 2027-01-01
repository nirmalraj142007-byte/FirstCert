package firstcert.app.fixtures;

import firstcert.app.eval.SliceFetcher;
import firstcert.app.pipeline.LogAccess;
import firstcert.ct.CtFetchException;
import firstcert.ct.CtFetchException.Reason;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogEntry;
import firstcert.ct.LogFiles;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.MerkleTree;
import firstcert.ct.MerkleVerifier;
import firstcert.ct.TileClient;
import firstcert.ct.TileClient.Body;
import firstcert.ct.TileSource;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.LongStream;

/**
 * Copies full data tiles of a log, the level-0 hash tile of each, and the hash tiles that lead from
 * them to the signed root, as the log sends them. It downloads like {@link SliceFetcher}; tiles
 * that are there are not fetched again, so an interrupted copy goes on where it stopped.
 */
public final class LogCopier {
  private static final int HASH_BYTES = 32;

  private final TileClient client;
  private final LogAccess access;
  private final LogInfo log;
  private final SavedLog saved;
  private final TileSource copying;

  /**
   * A copier for one log.
   *
   * @param access through which the client is used
   */
  public LogCopier(TileClient client, LogAccess access, LogInfo log, SavedLog saved) {
    this.client = client;
    this.access = access;
    this.log = log;
    this.saved = saved;
    this.copying = access.tiles((l, tile, width) -> copy(client, l, tile, width));
  }

  /**
   * What a copy holds and what this run did.
   *
   * @param tiles data tiles of the range, all there now
   * @param fetched how many of them this run has fetched
   * @param bytes size on disk of the data tiles and their hash tiles
   */
  public record Result(long tiles, long fetched, long bytes) {}

  /** One data tile and its hash tile, checked against each other before anything is saved. */
  private DecodedTile copy(TileClient client, LogInfo from, long tile, int width) {
    String dataPath = TileClient.dataTilePath(tile, width);
    String hashPath = TileClient.leafHashTilePath(tile);
    Body data = client.fetch(from, dataPath);
    DecodedTile decoded = LeafDecoder.decodeTile(data.content(), from.name(), tile, width);
    Body hashes = client.fetch(from, hashPath);
    requireHashes(tile, decoded.entries(), hashes.content());
    try {
      saved.write(hashPath, hashes);
      saved.write(dataPath, data); // last: the data tile alone tells that both are there
    } catch (IOException e) {
      throw new UncheckedIOException("cannot save tile " + tile, e);
    }
    return decoded;
  }

  private static void requireHashes(long tile, List<LogEntry> entries, byte[] hashes) {
    boolean same = hashes.length == TileClient.FULL_WIDTH * HASH_BYTES;
    for (LogEntry e : entries) {
      int at = (int) (e.index() % TileClient.FULL_WIDTH) * HASH_BYTES;
      same = same && Arrays.equals(hashes, at, at + HASH_BYTES, e.leafHash(), 0, HASH_BYTES);
    }
    if (!same) {
      throw new CtFetchException(
          Reason.BAD_BODY, "the hash tile does not belong to data tile " + tile);
    }
  }

  /** Copies what is missing of these tiles. */
  public void copy(List<Long> tiles) throws IOException {
    for (long tile : tiles) {
      if (Thread.currentThread().isInterrupted()) {
        throw new InterruptedIOException("stopped before tile " + tile);
      }
      if (!isSaved(tile)) {
        copying.fetch(log, tile, TileClient.FULL_WIDTH);
      }
    }
  }

  /**
   * Copies what is missing of tiles {@code from} (inclusive) to {@code to} (exclusive).
   *
   * @param threads requests at the same time
   */
  public Result copy(long from, long to, int threads) throws IOException {
    long before = size(from, to).tiles();
    SliceFetcher.inChunks(
        log.name(),
        threads,
        from,
        to,
        (first, end) -> !isSaved(first, end),
        (first, end) -> {
          copy(range(first, end));
          return true;
        });
    Result now = size(from, to);
    if (now.tiles() != to - from) {
      throw new IllegalStateException("tiles are missing after the download: " + now);
    }
    return new Result(now.tiles(), now.tiles() - before, now.bytes());
  }

  /**
   * Copies the hash tiles that prove the saved tiles of a range with the saved checkpoint, as far
   * as they are missing. Nothing is saved unless every tile of the range is proven.
   *
   * @return how many were fetched
   */
  public int copyHashTiles(long from, long to) throws IOException {
    Map<String, Body> fetched = new LinkedHashMap<>();
    LogFiles files =
        (l, path) -> {
          try {
            Optional<byte[]> there = saved.content(path);
            if (there.isPresent()) {
              return there.get();
            }
          } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + path, e);
          }
          Body body = access.call(l, path, () -> client.fetch(l, path));
          fetched.put(path, body);
          return body.content();
        };
    MerkleVerifier verifier = new MerkleVerifier(files.checkpoint(log), files, log);
    for (long tile = from; tile < to; tile++) {
      byte[] leaves = files.read(log, TileClient.leafHashTilePath(tile));
      MerkleVerifier.Result r = verifier.verify(tile, MerkleTree.tileRoot(leaves));
      if (!r.ok()) {
        throw new CtFetchException(Reason.BAD_BODY, log.name() + ": " + r.reason());
      }
    }
    for (Map.Entry<String, Body> f : fetched.entrySet()) {
      saved.write(f.getKey(), f.getValue());
    }
    return fetched.size();
  }

  /** What is there of a range; nothing is fetched. */
  public Result size(long from, long to) throws IOException {
    long tiles = 0;
    long bytes = 0;
    for (long tile : range(from, to)) {
      if (isSaved(tile)) {
        tiles++;
        bytes += saved.size(TileClient.dataTilePath(tile, TileClient.FULL_WIDTH));
        bytes += saved.size(TileClient.leafHashTilePath(tile));
      }
    }
    return new Result(tiles, 0, bytes);
  }

  private boolean isSaved(long from, long to) {
    return range(from, to).stream().allMatch(this::isSaved);
  }

  private boolean isSaved(long tile) {
    try {
      return saved.size(TileClient.dataTilePath(tile, TileClient.FULL_WIDTH)) >= 0
          && saved.size(TileClient.leafHashTilePath(tile)) >= 0;
    } catch (IOException e) {
      throw new UncheckedIOException("cannot look for tile " + tile, e);
    }
  }

  private static List<Long> range(long from, long to) {
    return LongStream.range(from, to).boxed().toList();
  }
}
