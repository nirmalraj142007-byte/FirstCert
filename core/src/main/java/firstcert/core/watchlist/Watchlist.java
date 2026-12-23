package firstcert.core.watchlist;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.hash.Hashing;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The brands to protect, and the fingerprints of all domains on the Tranco list they came from.
 *
 * <p>The JSON file holds the brands, the Tranco list ID and the SHA-256 of the list file. The
 * fingerprints (one per listed domain, about 8 MB) are not in it: {@link #load} recomputes them
 * from the list file.
 */
public final class Watchlist {
  private static final Pattern LABEL = Pattern.compile("[a-z0-9-]{1,63}");
  private static final Pattern LIST_ID = Pattern.compile("[A-Za-z0-9]+");
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

  private final List<Brand> brands;
  private final String trancoListId;
  private final String trancoFileSha256;
  private final long[] fingerprints;

  /**
   * Creates a watchlist from its parts.
   *
   * @param brands distinct labels, with ids equal to list positions
   * @param trancoFileSha256 SHA-256 of the gzipped list file, in lowercase hex
   * @param trancoRegistrableFingerprints ascending
   */
  public Watchlist(
      List<Brand> brands,
      String trancoListId,
      String trancoFileSha256,
      long[] trancoRegistrableFingerprints) {
    this.brands = List.copyOf(brands);
    this.trancoListId = trancoListId;
    this.trancoFileSha256 = trancoFileSha256;
    this.fingerprints = trancoRegistrableFingerprints.clone();
    check(LIST_ID.matcher(trancoListId).matches(), "bad Tranco list id");
    check(SHA256.matcher(trancoFileSha256).matches(), "bad Tranco file SHA-256");
    Set<String> labels = new HashSet<>();
    for (int i = 0; i < this.brands.size(); i++) {
      Brand b = this.brands.get(i);
      check(b.id() == i, "brand " + i + " has id " + b.id());
      check(LABEL.matcher(b.label()).matches(), "brand " + i + " has a bad label");
      check(labels.add(b.label()), "duplicate label " + b.label());
    }
    for (int i = 1; i < fingerprints.length; i++) {
      check(fingerprints[i - 1] < fingerprints[i], "fingerprints are not ascending");
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new WatchlistException(WatchlistException.Reason.MALFORMED_WATCHLIST, message);
    }
  }

  /** The brands; a brand's id is its position. */
  public List<Brand> brands() {
    return brands;
  }

  public String trancoListId() {
    return trancoListId;
  }

  /** SHA-256 of the gzipped Tranco list file, in hex. */
  public String trancoFileSha256() {
    return trancoFileSha256;
  }

  /** Ascending SipHash-2-4 values of every registrable domain on the Tranco list (a copy). */
  public long[] trancoRegistrableFingerprints() {
    return fingerprints.clone();
  }

  /** The fingerprint of one registrable domain (lowercase punycode). */
  public static long fingerprint(String registrable) {
    return TrancoList.fingerprint(registrable);
  }

  /** SHA-256 of the JSON file that {@link #save} writes. */
  public byte[] sha256() {
    return Hashing.sha256().hashBytes(json()).asBytes();
  }

  /** Writes the JSON file. The same watchlist always gives the same bytes. */
  public void save(Path json) {
    try {
      Path dir = json.toAbsolutePath().getParent();
      if (dir != null) {
        Files.createDirectories(dir);
      }
      Files.write(json, json());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write watchlist " + json, e);
    }
  }

  // Written by hand: one brand per line keeps diffs readable, and no value needs escaping.
  private byte[] json() {
    StringBuilder out = new StringBuilder(64 * brands.size() + 256);
    out.append("{\n  \"tranco_list_id\": \"").append(trancoListId);
    out.append("\",\n  \"tranco_file_sha256\": \"").append(trancoFileSha256);
    out.append("\",\n  \"brands\": [");
    String separator = "\n";
    for (Brand b : brands) {
      out.append(separator).append("    {\"id\": ").append(b.id());
      out.append(", \"label\": \"").append(b.label());
      out.append("\", \"tranco_rank\": ").append(b.trancoRank());
      out.append(", \"tier\": ").append(b.tier()).append('}');
      separator = ",\n";
    }
    return out.append("\n  ]\n}\n").toString().getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Loads {@code <data>/watchlist/<name>.json} with the Tranco list {@code
   * <data>/tranco/<ID>.csv.gz} next to it.
   */
  public static Watchlist load(Path json) {
    JsonNode root = parse(json);
    Path list = Path.of("..", "tranco", text(root, "tranco_list_id") + ".csv.gz");
    return load(root, json.toAbsolutePath().resolveSibling(list).normalize());
  }

  /** Loads a watchlist with the Tranco list file at an explicit path. */
  public static Watchlist load(Path json, Path trancoCsvGz) {
    return load(parse(json), trancoCsvGz);
  }

  private static Watchlist load(JsonNode root, Path trancoCsvGz) {
    List<Brand> brands = new ArrayList<>();
    JsonNode array = root.path("brands");
    check(array.isArray(), "no brands array");
    for (JsonNode b : array) {
      brands.add(
          new Brand(
              integer(b, "id"), text(b, "label"), integer(b, "tranco_rank"), integer(b, "tier")));
    }
    String expected = text(root, "tranco_file_sha256");
    TrancoList list = TrancoList.read(trancoCsvGz);
    if (!list.fileSha256().equals(expected)) {
      throw new WatchlistException(
          WatchlistException.Reason.TRANCO_MISMATCH,
          trancoCsvGz + " has SHA-256 " + list.fileSha256() + ", the watchlist needs " + expected);
    }
    return new Watchlist(brands, text(root, "tranco_list_id"), expected, list.fingerprints());
  }

  private static JsonNode parse(Path json) {
    try {
      return new ObjectMapper().readTree(Files.readAllBytes(json));
    } catch (JsonProcessingException e) {
      throw new WatchlistException(
          WatchlistException.Reason.MALFORMED_WATCHLIST, json + ": " + e.getOriginalMessage());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read watchlist " + json, e);
    }
  }

  private static String text(JsonNode node, String field) {
    JsonNode v = node.path(field);
    check(v.isTextual(), "missing text field " + field);
    return v.textValue();
  }

  private static int integer(JsonNode node, String field) {
    JsonNode v = node.path(field);
    check(v.isInt(), "missing integer field " + field);
    return v.intValue();
  }
}
