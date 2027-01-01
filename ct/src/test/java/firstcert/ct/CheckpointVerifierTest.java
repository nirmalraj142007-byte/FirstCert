package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.ct.CheckpointInvalidException.Reason;
import firstcert.ct.LogList.LogInfo;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/** The real checkpoint of the fixtures, and ones signed here with keys of the test. */
class CheckpointVerifierTest {
  private static final LogInfo LOG = Fixtures.INFO;
  private static final String NOTE = Fixtures.checkpoint();
  private static final String OWN_LINE =
      NOTE.lines().filter(l -> l.contains(" mbHX0g")).findFirst().orElseThrow();

  private static VerifiedCheckpoint verify(String note, LogInfo log) {
    return CheckpointVerifier.verify(Checkpoint.parse(note), log);
  }

  private static void assertRefused(Reason expected, String note, LogInfo log) {
    CheckpointInvalidException e =
        assertThrows(CheckpointInvalidException.class, () -> verify(note, log));
    assertEquals(expected, e.reason(), e.getMessage());
  }

  private static LogInfo withKey(LogInfo log, byte[] id, byte[] key) {
    return new LogInfo(
        log.operator(),
        log.description(),
        id,
        key,
        log.origin(),
        log.monitoringPrefix(),
        log.temporalStart(),
        log.temporalEnd(),
        log.state());
  }

  private static byte[] sha256(byte[] data) {
    return MerkleTree.sha256().digest(data);
  }

  @Test
  void theRealCheckpointVerifies() {
    VerifiedCheckpoint c = verify(NOTE, LOG);
    assertEquals(1945694849L, c.treeSize());
    assertArrayEquals(Checkpoint.parse(NOTE).rootHash(), c.rootHash());
    assertEquals(Instant.parse("2026-12-21T11:03:41.424Z"), c.signedAt());
    assertEquals(NOTE, c.rawNote());
  }

  @Test
  void anyChangeOfWhatWasSignedIsRefused() {
    byte[] root = Checkpoint.parse(NOTE).rootHash();
    String text = Base64.getEncoder().encodeToString(root);
    root[17] ^= 1;
    String other = Base64.getEncoder().encodeToString(root);
    assertRefused(Reason.BAD_SIGNATURE, NOTE.replace(text, other), LOG);
    assertRefused(Reason.BAD_SIGNATURE, NOTE.replace("1945694849", "1945694850"), LOG);

    // Byte 4 to 11 of the line are the timestamp, 12 to 15 the header, and then the signature.
    assertRefused(Reason.BAD_SIGNATURE, withOwnLine(11, 1), LOG);
    assertRefused(Reason.SIGNATURE_FORMAT, withOwnLine(4, 0x80), LOG);
    assertRefused(Reason.SIGNATURE_FORMAT, withOwnLine(12, 1), LOG);
    assertRefused(Reason.SIGNATURE_FORMAT, withOwnLine(13, 2), LOG);
    assertRefused(Reason.SIGNATURE_FORMAT, withOwnLine(15, 1), LOG);
    assertRefused(Reason.BAD_SIGNATURE, withOwnLine(40, 1), LOG);
    assertRefused(Reason.NO_LOG_SIGNATURE, withOwnLine(0, 1), LOG);
  }

  /** The note with one byte of the log's signature changed. */
  private static String withOwnLine(int at, int bits) {
    int text = OWN_LINE.lastIndexOf(' ') + 1;
    byte[] line = Base64.getDecoder().decode(OWN_LINE.substring(text));
    line[at] ^= (byte) bits;
    return NOTE.replace(OWN_LINE.substring(text), Base64.getEncoder().encodeToString(line));
  }

  @Test
  void aWrongKeyIsRefused() throws GeneralSecurityException {
    byte[] other = keys("EC", 256).getPublic().getEncoded();
    assertRefused(Reason.NO_LOG_SIGNATURE, NOTE, withKey(LOG, sha256(other), other));
    assertRefused(Reason.BAD_KEY, NOTE, withKey(LOG, LOG.logId(), other));
    byte[] none = {1, 2, 3};
    assertRefused(Reason.BAD_KEY, NOTE, withKey(LOG, sha256(none), none));
  }

  @Test
  void theNameMustBeThatOfTheLogAndExtensionsAreForbidden() {
    assertRefused(Reason.WRONG_ORIGIN, NOTE.replaceFirst("2027h1", "2027h2"), LOG);
    assertRefused(Reason.EXTENSION_LINES, NOTE.replaceFirst("\n\n", "\nmore\n\n"), LOG);
    String otherName = OWN_LINE.replace("2027h1", "2027h2");
    assertRefused(Reason.NO_LOG_SIGNATURE, NOTE.replace(OWN_LINE, otherName), LOG);
  }

  @Test
  void bothKindsOfKeysWorkAndEveryLineOfTheLogMustBeRight() throws GeneralSecurityException {
    for (String type : new String[] {"EC", "RSA"}) {
      KeyPair keys = keys(type, type.equals("EC") ? 256 : 2048);
      byte[] key = keys.getPublic().getEncoded();
      LogInfo log = withKey(LOG, sha256(key), key);
      String text =
          log.origin() + "\n7\n" + Base64.getEncoder().encodeToString(new byte[32]) + "\n";
      String first = line(log, keys, 1_000, 7);
      String second = line(log, keys, 2_000, 7);
      assertEquals(
          Instant.ofEpochMilli(2_000), verify(text + "\n" + second + first, log).signedAt());
      String ofAnotherSize = line(log, keys, 3_000, 8);
      assertRefused(Reason.BAD_SIGNATURE, text + "\n" + first + ofAnotherSize, log);
    }
  }

  private static KeyPair keys(String type, int bits) throws GeneralSecurityException {
    KeyPairGenerator g = KeyPairGenerator.getInstance(type);
    g.initialize(bits);
    return g.generateKeyPair();
  }

  /** A signature line for a tree of zeros, made from the text of the specifications. */
  private static String line(LogInfo log, KeyPair keys, long millis, long size)
      throws GeneralSecurityException {
    boolean ec = keys.getPublic().getAlgorithm().equals("EC");
    Signature s = Signature.getInstance(ec ? "SHA256withECDSA" : "SHA256withRSA");
    s.initSign(keys.getPrivate());
    s.update(ByteBuffer.allocate(50).put(1, (byte) 1).putLong(2, millis).putLong(10, size));
    byte[] signature = s.sign();
    byte[] name = (log.origin() + "\n\u0005").getBytes(StandardCharsets.UTF_8);
    byte[] id = sha256(ByteBuffer.allocate(name.length + 32).put(name).put(log.logId()).array());
    byte[] body =
        ByteBuffer.allocate(16 + signature.length)
            .put(Arrays.copyOf(id, 4))
            .putLong(millis)
            .put((byte) 4)
            .put((byte) (ec ? 3 : 1))
            .putShort((short) signature.length)
            .put(signature)
            .array();
    return "\u2014 " + log.origin() + " " + Base64.getEncoder().encodeToString(body) + "\n";
  }
}
