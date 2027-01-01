package firstcert.ct;

import firstcert.ct.MalformedCheckpointException.Reason;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * A log checkpoint (c2sp.org/tlog-checkpoint) in signed-note form (c2sp.org/signed-note).
 * Signatures are parsed here and verified by {@link CheckpointVerifier}.
 */
// byte[] components are part of the phase-1 interface; equals() compares them by identity.
@SuppressWarnings("ArrayRecordComponent")
public record Checkpoint(
    String origin, long treeSize, byte[] rootHash, List<NoteSignature> signatures, String rawNote) {

  private static final String SIG_PREFIX = "\u2014 ";

  /** One signature line: {@code — <name> base64(keyHash4 || signature)}. */
  @SuppressWarnings("ArrayRecordComponent")
  public record NoteSignature(String name, byte[] keyHash4, byte[] signature) {}

  /** Parses a signed-note checkpoint; throws {@link MalformedCheckpointException}. */
  public static Checkpoint parse(String note) {
    for (int i = 0; i < note.length(); i++) {
      char c = note.charAt(i);
      if (c < 0x20 && c != '\n') {
        throw new MalformedCheckpointException(Reason.FORMAT, "control character at " + i);
      }
    }
    if (!note.endsWith("\n")) {
      throw new MalformedCheckpointException(Reason.FORMAT, "note does not end in a newline");
    }
    // The text is separated from the signatures by the last empty line.
    int sep = note.lastIndexOf("\n\n");
    if (sep < 0) {
      throw new MalformedCheckpointException(Reason.FORMAT, "no blank line before signatures");
    }
    String text = note.substring(0, sep + 1);
    String sigBlock = note.substring(sep + 2);
    List<String> lines = Arrays.asList(text.substring(0, text.length() - 1).split("\n", -1));
    if (lines.size() < 3) {
      throw new MalformedCheckpointException(Reason.FORMAT, "fewer than three text lines");
    }
    for (String line : lines) {
      if (line.isEmpty()) {
        throw new MalformedCheckpointException(Reason.FORMAT, "empty line in checkpoint body");
      }
    }
    String origin = lines.get(0);
    long treeSize = parseTreeSize(lines.get(1));
    byte[] rootHash = decodeCanonical(lines.get(2), Reason.ROOT_HASH);
    if (rootHash.length != 32) {
      throw new MalformedCheckpointException(Reason.ROOT_HASH, "root hash is not 32 bytes");
    }
    if (sigBlock.isEmpty()) {
      throw new MalformedCheckpointException(Reason.SIGNATURE, "no signature lines");
    }
    List<NoteSignature> sigs = new ArrayList<>();
    for (String line : sigBlock.substring(0, sigBlock.length() - 1).split("\n", -1)) {
      sigs.add(parseSignature(line));
    }
    return new Checkpoint(origin, treeSize, rootHash, List.copyOf(sigs), note);
  }

  private static long parseTreeSize(String s) {
    if (s.isEmpty() || s.length() > 19 || (s.length() > 1 && s.charAt(0) == '0')) {
      throw new MalformedCheckpointException(Reason.TREE_SIZE, "bad tree size: " + s);
    }
    for (int i = 0; i < s.length(); i++) {
      if (s.charAt(i) < '0' || s.charAt(i) > '9') {
        throw new MalformedCheckpointException(Reason.TREE_SIZE, "bad tree size: " + s);
      }
    }
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      throw new MalformedCheckpointException(Reason.TREE_SIZE, "tree size out of range: " + s);
    }
  }

  private static NoteSignature parseSignature(String line) {
    if (!line.startsWith(SIG_PREFIX)) {
      throw new MalformedCheckpointException(Reason.SIGNATURE, "signature line without em dash");
    }
    String rest = line.substring(SIG_PREFIX.length());
    int space = rest.indexOf(' ');
    if (space <= 0 || rest.indexOf(' ', space + 1) >= 0) {
      throw new MalformedCheckpointException(Reason.SIGNATURE, "bad signature line");
    }
    String name = rest.substring(0, space);
    if (name.contains("+")) {
      throw new MalformedCheckpointException(Reason.SIGNATURE, "key name contains '+'");
    }
    byte[] raw = decodeCanonical(rest.substring(space + 1), Reason.SIGNATURE);
    if (raw.length < 5) {
      throw new MalformedCheckpointException(Reason.SIGNATURE, "signature shorter than 5 bytes");
    }
    return new NoteSignature(
        name, Arrays.copyOfRange(raw, 0, 4), Arrays.copyOfRange(raw, 4, raw.length));
  }

  /** Decodes standard padded base64 and rejects non-canonical encodings. */
  private static byte[] decodeCanonical(String s, Reason reason) {
    byte[] out;
    try {
      out = Base64.getDecoder().decode(s);
    } catch (IllegalArgumentException e) {
      throw new MalformedCheckpointException(reason, "invalid base64");
    }
    if (!Base64.getEncoder().encodeToString(out).equals(s)) {
      throw new MalformedCheckpointException(reason, "non-canonical base64");
    }
    return out;
  }
}
