package firstcert.ct;

import firstcert.ct.MalformedEntryException.Reason;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.x509.Certificate;
import org.bouncycastle.asn1.x509.TBSCertificate;

/** Identifies the same certificate across logs and across precert/final-cert pairs. */
public final class Dedupe {
  private Dedupe() {}

  /**
   * SHA-256(issuer DN DER || serial bytes) of the entry's TBSCertificate. A precert's TBS carries
   * the final issuer (RFC 6962 3.2), so a precert and its certificate share a key.
   */
  public static byte[] dedupeKey(LogEntry e) {
    TBSCertificate tbs;
    try {
      ASN1Primitive der = ASN1Primitive.fromByteArray(e.certOrTbsDer());
      tbs =
          e.type() == EntryType.X509_ENTRY
              ? Certificate.getInstance(der).getTBSCertificate()
              : TBSCertificate.getInstance(der);
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      sha.update(tbs.getIssuer().getEncoded(ASN1Encoding.DER));
      sha.update(tbs.getSerialNumber().getValue().toByteArray());
      return sha.digest();
    } catch (IOException | RuntimeException ex) {
      throw new MalformedEntryException(
          Reason.BAD_CERTIFICATE, "entry " + e.index() + ": unparseable certificate", ex);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 missing from the JDK", ex);
    }
  }
}
