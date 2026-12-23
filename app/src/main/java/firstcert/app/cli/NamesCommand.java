package firstcert.app.cli;

import firstcert.core.normalize.NormalizeResult;
import firstcert.core.normalize.Normalized;
import firstcert.core.normalize.Normalizer;
import firstcert.core.normalize.Rejected;
import firstcert.ct.CertNames;
import firstcert.ct.LeafDecoder;
import firstcert.ct.LeafDecoder.DecodedTile;
import firstcert.ct.LogEntry;
import firstcert.ct.MalformedEntryException;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code names --tile <path> --first-index <n>}: one line per certificate name in a saved data
 * tile: index, normalized ascii, registrable domain; or index, REJECTED, reason.
 */
final class NamesCommand {
  private static final Logger LOG = LoggerFactory.getLogger(NamesCommand.class);

  private NamesCommand() {}

  static void run(List<String> args, PrintStream out) {
    Args a = Args.parse(args, Set.of());
    Path path = Path.of(a.required("tile"));
    long firstIndex = firstIndex(a.required("first-index"));
    byte[] tile;
    try {
      tile = Files.readAllBytes(path);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read tile " + path, e);
    }
    DecodedTile d = LeafDecoder.decode(tile, firstIndex);
    Normalizer normalizer = new Normalizer();
    for (LogEntry e : d.entries()) {
      CertNames names;
      try {
        names = CertNames.extract(e);
      } catch (MalformedEntryException ex) {
        LOG.warn("entry {} rejected: {}", e.index(), ex.getMessage());
        out.println(e.index() + "\tREJECTED\t" + ex.reason());
        continue;
      }
      List<String> raw = new ArrayList<>(names.dnsNames());
      names.commonName().ifPresent(raw::add);
      if (raw.isEmpty()) {
        out.println(e.index() + "\tNO_NAMES");
      }
      for (String name : raw) {
        out.println(e.index() + "\t" + describe(normalizer.normalize(name)));
      }
    }
    if (!d.rejected().isEmpty()) {
      LOG.warn("tile {}: rejected {}", path, d.rejected());
    }
  }

  // Raw rejected names are not printed: they are untrusted and may hold terminal escapes.
  private static String describe(NormalizeResult result) {
    return switch (result) {
      case Normalized n -> n.name().ascii() + "\t" + n.name().registrable();
      case Rejected r -> "REJECTED\t" + r.reason();
    };
  }

  private static long firstIndex(String value) {
    try {
      long n = Long.parseLong(value);
      if (n >= 0) {
        return n;
      }
    } catch (NumberFormatException e) {
      // reported below
    }
    throw new Args.UsageException("--first-index must be a non-negative integer, got " + value);
  }
}
