package firstcert.app.pipeline;

import firstcert.ct.Checkpoint;
import firstcert.ct.CheckpointVerifier;
import firstcert.ct.LogList.LogInfo;
import firstcert.ct.VerifiedCheckpoint;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;

/** The fixture log with a key of the tests, so that checkpoints of any size can be signed. */
public final class TestLog {
  private static final KeyPair KEYS = keys();

  public static final LogInfo INFO = info();

  private TestLog() {}

  /** A checkpoint with this root that went through the real verifier. */
  public static VerifiedCheckpoint checkpoint(long size, byte[] root) {
    return CheckpointVerifier.verify(Checkpoint.parse(note(size, root)), INFO);
  }

  /** The note that the log would send. */
  public static String note(long size, byte[] root) {
    long millis = 1_798_761_600_000L + size;
    String signedAs = INFO.origin();
    try {
      ByteArrayOutputStream name = new ByteArrayOutputStream();
      name.writeBytes(signedAs.getBytes(StandardCharsets.UTF_8));
      name.writeBytes(new byte[] {'\n', 5});
      name.writeBytes(INFO.logId());
      Signature s = Signature.getInstance("SHA256withECDSA");
      s.initSign(KEYS.getPrivate());
      s.update(
          ByteBuffer.allocate(50)
              .putShort((short) 1)
              .putLong(millis)
              .putLong(size)
              .put(root)
              .flip());
      byte[] signature = s.sign();
      ByteArrayOutputStream line = new ByteArrayOutputStream();
      try (DataOutputStream out = new DataOutputStream(line)) {
        out.write(Arrays.copyOf(sha256(name.toByteArray()), 4));
        out.writeLong(millis);
        out.writeShort(0x0403);
        out.writeShort(signature.length);
        out.write(signature);
      }
      Base64.Encoder b64 = Base64.getEncoder();
      return signedAs
          + "\n"
          + size
          + "\n"
          + b64.encodeToString(root)
          + "\n\n\u2014 "
          + signedAs
          + " "
          + b64.encodeToString(line.toByteArray())
          + "\n";
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] sha256(byte[] data) throws GeneralSecurityException {
    return MessageDigest.getInstance("SHA-256").digest(data);
  }

  private static KeyPair keys() {
    try {
      KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
      g.initialize(256);
      return g.generateKeyPair();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static LogInfo info() {
    LogInfo log = PipelineFixtures.LOG;
    byte[] key = KEYS.getPublic().getEncoded();
    try {
      return new LogInfo(
          log.operator(),
          log.description(),
          sha256(key),
          key,
          "test.example/" + log.name(),
          log.monitoringPrefix(),
          log.temporalStart(),
          log.temporalEnd(),
          log.state());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
