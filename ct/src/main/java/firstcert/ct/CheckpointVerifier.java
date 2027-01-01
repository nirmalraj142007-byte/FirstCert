package firstcert.ct;

import firstcert.ct.Checkpoint.NoteSignature;
import firstcert.ct.CheckpointInvalidException.Reason;
import firstcert.ct.LogList.LogInfo;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Checks that a checkpoint was signed by its log (c2sp.org/static-ct-api, "Checkpoints").
 *
 * <p>The log's line is the one with its name, which is the origin, and its key id: the first four
 * bytes of SHA-256(name || 0x0A || 0x05 || log id). It holds
 *
 * <pre>
 * struct {
 *   uint64 timestamp;
 *   TreeHeadSignature signature;  // RFC 6962 3.5: hash 1, algorithm 1, length 2, signature
 * } RFC6962NoteSignature;
 * </pre>
 *
 * and signs version, signature type, timestamp, tree size and root. Lines of other names or keys
 * are ignored, as signed-note demands.
 */
public final class CheckpointVerifier {
  private static final byte NOTE_TYPE_RFC6962 = 0x05;
  private static final byte HASH_SHA256 = 4;
  private static final int HEADER_BYTES = 8 + 1 + 1 + 2;

  private CheckpointVerifier() {}

  /**
   * Returns the checkpoint if the log has signed it.
   *
   * @throws CheckpointInvalidException if it has not; the caller must not go on with it
   */
  public static VerifiedCheckpoint verify(Checkpoint c, LogInfo log) {
    if (!c.origin().equals(log.origin())) {
      throw new CheckpointInvalidException(
          Reason.WRONG_ORIGIN, "expected " + log.origin() + ", got " + c.origin());
    }
    if (c.rawNote().indexOf("\n\n") != endOfThirdLine(c.rawNote())) {
      throw new CheckpointInvalidException(Reason.EXTENSION_LINES, c.origin());
    }
    Key key = Key.of(log);
    byte[] keyId = keyId(log);
    Instant signedAt = null;
    for (NoteSignature s : c.signatures()) {
      // Every line of a known key has to be right, not just one of them.
      if (s.name().equals(log.origin()) && Arrays.equals(s.keyHash4(), keyId)) {
        Instant at = verify(c, s.signature(), key);
        signedAt = signedAt == null || at.isAfter(signedAt) ? at : signedAt;
      }
    }
    if (signedAt == null) {
      throw new CheckpointInvalidException(Reason.NO_LOG_SIGNATURE, c.origin());
    }
    return new VerifiedCheckpoint(c, signedAt);
  }

  private static int endOfThirdLine(String note) {
    int end = -1;
    for (int i = 0; i < 3; i++) {
      end = note.indexOf('\n', end + 1);
    }
    return end;
  }

  private static byte[] keyId(LogInfo log) {
    byte[] name = log.origin().getBytes(StandardCharsets.UTF_8);
    byte[] text =
        ByteBuffer.allocate(name.length + 2 + log.logId().length)
            .put(name)
            .put((byte) '\n')
            .put(NOTE_TYPE_RFC6962)
            .put(log.logId())
            .array();
    return Arrays.copyOf(MerkleTree.sha256().digest(text), 4);
  }

  /**
   * The log's key and what RFC 6962 calls and Java calls its algorithm.
   *
   * @param code SignatureAlgorithm of RFC 5246: 1 RSA, 3 ECDSA
   */
  private record Key(PublicKey key, byte code, String algorithm) {
    static Key of(LogInfo log) {
      if (!Arrays.equals(MerkleTree.sha256().digest(log.publicKeyDer()), log.logId())) {
        throw new CheckpointInvalidException(
            Reason.BAD_KEY, "the id of " + log.name() + " is not the hash of its key");
      }
      Key ec = of(log, "EC", (byte) 3, "SHA256withECDSA");
      Key any = ec == null ? of(log, "RSA", (byte) 1, "SHA256withRSA") : ec;
      if (any == null) {
        throw new CheckpointInvalidException(
            Reason.BAD_KEY, "the key of " + log.name() + " is neither ECDSA nor RSA");
      }
      return any;
    }

    private static @Nullable Key of(LogInfo log, String type, byte code, String algorithm) {
      try {
        PublicKey key =
            KeyFactory.getInstance(type).generatePublic(new X509EncodedKeySpec(log.publicKeyDer()));
        return new Key(key, code, algorithm);
      } catch (GeneralSecurityException notThisType) {
        return null;
      }
    }
  }

  private static Instant verify(Checkpoint c, byte[] body, Key key) {
    ByteBuffer in = ByteBuffer.wrap(body);
    if (body.length < HEADER_BYTES) {
      throw new CheckpointInvalidException(Reason.SIGNATURE_FORMAT, body.length + " bytes");
    }
    long timestamp = in.getLong();
    byte hash = in.get();
    byte algorithm = in.get();
    int length = Short.toUnsignedInt(in.getShort());
    if (timestamp < 0
        || hash != HASH_SHA256
        || algorithm != key.code()
        || length != in.remaining()) {
      throw new CheckpointInvalidException(
          Reason.SIGNATURE_FORMAT,
          "hash " + hash + ", algorithm " + algorithm + ", length " + length);
    }
    byte[] treeHead =
        ByteBuffer.allocate(2 + 8 + 8 + MerkleTree.HASH_BYTES)
            .put((byte) 0) // v1
            .put((byte) 1) // tree_hash
            .putLong(timestamp)
            .putLong(c.treeSize())
            .put(c.rootHash())
            .array();
    try {
      Signature s = Signature.getInstance(key.algorithm());
      s.initVerify(key.key());
      s.update(treeHead);
      if (!s.verify(body, HEADER_BYTES, length)) {
        throw new CheckpointInvalidException(Reason.BAD_SIGNATURE, c.origin());
      }
    } catch (SignatureException e) {
      throw new CheckpointInvalidException(Reason.BAD_SIGNATURE, c.origin(), e);
    } catch (GeneralSecurityException e) {
      throw new CheckpointInvalidException(Reason.BAD_KEY, c.origin(), e);
    }
    return Instant.ofEpochMilli(timestamp);
  }
}
