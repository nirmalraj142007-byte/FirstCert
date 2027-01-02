package firstcert.ct;

import firstcert.ct.MalformedEntryException.Reason;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.Certificate;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.TBSCertificate;

/**
 * The names a certificate claims.
 *
 * @param dnsNames the dNSName entries of the subjectAltName extension, as written
 * @param commonName the subject CN, present only when the certificate has no subjectAltName
 * @param precert whether the entry is a precertificate
 * @param issuerOrganization the O of the issuer; for a precertificate that of the CA that issues
 *     the final certificate
 */
public record CertNames(
    List<String> dnsNames,
    Optional<String> commonName,
    boolean precert,
    Optional<String> issuerOrganization) {
  /** Cap on dNSName entries in one certificate. */
  public static final int MAX_NAMES = 1000;

  public CertNames {
    dnsNames = List.copyOf(dnsNames);
  }

  /**
   * Reads the names of one log entry.
   *
   * @throws MalformedEntryException {@code BAD_DER} if the certificate does not parse, {@code
   *     TOO_MANY_NAMES} if it has more than {@link #MAX_NAMES} dNSNames
   */
  public static CertNames extract(LogEntry e) {
    boolean precert = e.type() == EntryType.PRECERT_ENTRY;
    try {
      ASN1Primitive der = ASN1Primitive.fromByteArray(e.certOrTbsDer());
      TBSCertificate tbs =
          precert
              ? TBSCertificate.getInstance(der)
              : Certificate.getInstance(der).getTBSCertificate();
      Optional<String> issuer = last(tbs.getIssuer(), BCStyle.O);
      Extensions extensions = tbs.getExtensions();
      Extension san =
          extensions == null ? null : extensions.getExtension(Extension.subjectAlternativeName);
      if (san == null) {
        return new CertNames(List.of(), last(tbs.getSubject(), BCStyle.CN), precert, issuer);
      }
      List<String> names = new ArrayList<>();
      for (GeneralName name : GeneralNames.getInstance(san.getParsedValue()).getNames()) {
        if (name.getTagNo() != GeneralName.dNSName) {
          continue;
        }
        if (names.size() == MAX_NAMES) {
          throw new MalformedEntryException(
              Reason.TOO_MANY_NAMES, -1, "entry " + e.index() + " has over " + MAX_NAMES);
        }
        names.add(((ASN1String) name.getName()).getString());
      }
      return new CertNames(names, Optional.empty(), precert, issuer);
    } catch (MalformedEntryException ex) {
      throw ex;
    } catch (IOException | RuntimeException | StackOverflowError ex) {
      // StackOverflowError: the DER parser recurses once per nesting level of hostile input.
      throw new MalformedEntryException(
          Reason.BAD_DER, "entry " + e.index() + ": unparseable certificate", ex);
    }
  }

  /** The last (most specific) value of an attribute, if it is a string. */
  private static Optional<String> last(X500Name name, ASN1ObjectIdentifier attribute) {
    RDN[] rdns = name.getRDNs(attribute);
    if (rdns.length == 0) {
      return Optional.empty();
    }
    return rdns[rdns.length - 1].getFirst().getValue() instanceof ASN1String s
        ? Optional.of(s.getString())
        : Optional.empty();
  }
}
