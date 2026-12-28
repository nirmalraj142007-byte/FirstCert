package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.results.RunInfo;
import firstcert.core.match.BrandIndex;
import firstcert.core.score.Scorer;
import firstcert.core.score.ScorerConfig;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Shared helpers for the subcommands that write jobs to the database. */
final class JobSupport {
  private static final String DEFAULT_SCORER = "config/scorer-v1.json";

  private JobSupport() {}

  /** What the job row says about the index of {@link MatchCommand#index} and this process. */
  static Provenance provenance(Args a, BrandIndex index, Scorer scorer, Config config) {
    String file = a.get("index");
    return new Provenance(
        index.watchlist(),
        file == null ? null : sha256(Path.of(file)),
        HexFormat.of().parseHex(scorer.config().sha256()),
        RunInfo.create(config));
  }

  /** The scorer of --scorer, for the watchlist of the index. */
  static Scorer scorer(Args a, BrandIndex index) {
    return new Scorer(
        ScorerConfig.load(Path.of(a.get("scorer", DEFAULT_SCORER))), index.watchlist());
  }

  private static byte[] sha256(Path file) {
    // Not in one piece: the index of 200,000 brands has 160 MB.
    try (DigestInputStream in =
        new DigestInputStream(Files.newInputStream(file), MessageDigest.getInstance("SHA-256"))) {
      in.transferTo(OutputStream.nullOutputStream());
      return in.getMessageDigest().digest();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read index " + file, e);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 missing from the JDK", e);
    }
  }
}
