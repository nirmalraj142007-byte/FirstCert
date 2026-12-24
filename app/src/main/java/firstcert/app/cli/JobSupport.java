package firstcert.app.cli;

import firstcert.app.config.Config;
import firstcert.app.db.JobStore.Provenance;
import firstcert.app.results.RunInfo;
import firstcert.core.match.BrandIndex;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Shared helpers for the subcommands that write jobs to the database. */
final class JobSupport {
  private JobSupport() {}

  /** What the job row says about the index of {@link MatchCommand#index} and this process. */
  static Provenance provenance(Args a, BrandIndex index, Config config) {
    String file = a.get("index");
    return new Provenance(
        index.watchlist(), file == null ? null : sha256(Path.of(file)), RunInfo.create(config));
  }

  private static byte[] sha256(Path file) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read index " + file, e);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 missing from the JDK", e);
    }
  }
}
