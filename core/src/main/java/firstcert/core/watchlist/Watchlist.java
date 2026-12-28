package firstcert.core.watchlist;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.hash.Hashing;
import com.google.common.hash.HashingOutputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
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
 * The brands to protect, with the ID and file SHA-256 of the Tranco list they came from.
 *
 * <p>The listed domains themselves are not part of it: building an index also needs the {@link
 * TrancoList}.
 */
public final class Watchlist {
  private static final Pattern LABEL = Pattern.compile("[a-z0-9-]{1,63}");
  private static final Pattern LIST_ID = Pattern.compile("[A-Za-z0-9]+");
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

  private final List<Brand> brands;
  private final String trancoListId;
  private final String trancoFileSha256;

  /**
   * Creates a watchlist from its parts.
   *
   * @param brands distinct labels, with ids equal to list positions
   * @param trancoFileSha256 SHA-256 of the gzipped list file, in lowercase hex
   */
  public Watchlist(List<Brand> brands, String trancoListId, String trancoFileSha256) {
    this.brands = List.copyOf(brands);
    this.trancoListId = trancoListId;
    this.trancoFileSha256 = trancoFileSha256;
    check(LIST_ID.matcher(trancoListId).matches(), "bad Tranco list id");
    check(SHA256.matcher(trancoFileSha256).matches(), "bad Tranco file SHA-256");
    Set<String> labels = new HashSet<>();
    for (int i = 0; i < this.brands.size(); i++) {
      Brand b = this.brands.get(i);
      check(b.id() == i, "brand " + i + " has id " + b.id());
      check(LABEL.matcher(b.label()).matches(), "brand " + i + " has a bad label");
      check(labels.add(b.label()), "duplicate label " + b.label());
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

  /** Where the Tranco list belongs: {@code ../tranco/<ID>.csv.gz} from the JSON's directory. */
  public Path trancoFile(Path json) {
    Path list = Path.of("..", "tranco", trancoListId + ".csv.gz");
    return json.toAbsolutePath().resolveSibling(list).normalize();
  }

  /** SHA-256 of the JSON file that {@link #save} writes. */
  public byte[] sha256() {
    try (HashingOutputStream out =
        new HashingOutputStream(Hashing.sha256(), OutputStream.nullOutputStream())) {
      writeJson(out);
      return out.hash().asBytes();
    } catch (IOException e) {
      throw new IllegalStateException("a hash cannot fail", e);
    }
  }

  /** Writes the JSON file. The same watchlist always gives the same bytes. */
  public void save(Path json) {
    try {
      Path dir = json.toAbsolutePath().getParent();
      if (dir != null) {
        Files.createDirectories(dir);
      }
      try (OutputStream out = Files.newOutputStream(json)) {
        writeJson(out);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write watchlist " + json, e);
    }
  }

  // Written by hand: one brand per line keeps diffs readable, and no value needs escaping.
  // Not in one piece: the file of 200,000 brands has 16 MB.
  private void writeJson(OutputStream file) throws IOException {
    OutputStream out = new BufferedOutputStream(file, 1 << 16);
    write(out, "{\n  \"tranco_list_id\": \"" + trancoListId);
    write(out, "\",\n  \"tranco_file_sha256\": \"" + trancoFileSha256);
    write(out, "\",\n  \"brands\": [");
    String separator = "\n";
    StringBuilder line = new StringBuilder();
    for (Brand b : brands) {
      line.setLength(0);
      line.append(separator).append("    {\"id\": ").append(b.id());
      line.append(", \"label\": \"").append(b.label());
      line.append("\", \"tranco_rank\": ").append(b.trancoRank());
      line.append(", \"tier\": ").append(b.tier()).append('}');
      write(out, line.toString());
      separator = ",\n";
    }
    write(out, "\n  ]\n}\n");
    out.flush();
  }

  private static void write(OutputStream out, String s) throws IOException {
    out.write(s.getBytes(StandardCharsets.UTF_8));
  }

  /** Loads a JSON file written by {@link #save}. */
  public static Watchlist load(Path json) {
    ObjectMapper mapper = new ObjectMapper();
    ObjectNode rest = mapper.createObjectNode();
    List<Brand> brands = new ArrayList<>();
    boolean array = false;
    // One brand at a time: the tree of 200,000 brands would need more memory than an index.
    try (JsonParser in = mapper.createParser(json.toFile())) {
      if (in.nextToken() == JsonToken.START_OBJECT) {
        while (in.nextToken() == JsonToken.FIELD_NAME) {
          String field = in.currentName();
          if (in.nextToken() != JsonToken.START_ARRAY || !field.equals("brands")) {
            rest.set(field, mapper.readTree(in));
            continue;
          }
          array = true;
          while (in.nextToken() != JsonToken.END_ARRAY) {
            JsonNode b = mapper.readTree(in);
            brands.add(
                new Brand(
                    integer(b, "id"),
                    text(b, "label"),
                    integer(b, "tranco_rank"),
                    integer(b, "tier")));
          }
        }
      }
    } catch (JsonProcessingException e) {
      throw new WatchlistException(
          WatchlistException.Reason.MALFORMED_WATCHLIST, json + ": " + e.getOriginalMessage());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read watchlist " + json, e);
    }
    check(array, "no brands array");
    return new Watchlist(brands, text(rest, "tranco_list_id"), text(rest, "tranco_file_sha256"));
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
