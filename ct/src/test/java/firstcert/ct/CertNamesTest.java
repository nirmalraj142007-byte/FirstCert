package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.ct.MalformedEntryException.Reason;
import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.DERUTCTime;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.Certificate;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.TBSCertificate;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class CertNamesTest {

  @Test
  void everyFixtureEntryExtracts() throws IOException {
    List<LogEntry> entries = new ArrayList<>();
    for (long t : Fixtures.FULL_TILES) {
      entries.addAll(LeafDecoder.decode(Fixtures.dataTile(t, 256), t * 256).entries());
    }
    assertEquals(1280, entries.size());
    int precerts = 0;
    List<Long> nameless = new ArrayList<>();
    List<Long> namelessPrecerts = new ArrayList<>();
    for (LogEntry e : entries) {
      CertNames names = CertNames.extract(e);
      boolean precert = e.type() == EntryType.PRECERT_ENTRY;
      assertEquals(precert, names.precert());
      if (precert) {
        precerts++;
      }
      if (names.dnsNames().isEmpty() && names.commonName().isEmpty()) {
        assertOnlyIpAddresses(e);
        nameless.add(e.index());
        if (precert) {
          namelessPrecerts.add(e.index());
        }
      }
    }
    assertTrue(precerts > 0 && precerts < entries.size(), "both kinds are present");
    // Certificates for bare IP addresses have no DNS name to yield.
    assertEquals(12, nameless.size());
    assertEquals(List.of(1945694078L), namelessPrecerts);
    Map<String, Long> issuers =
        entries.stream()
            .map(e -> CertNames.extract(e).issuerOrganization().orElse("none"))
            .collect(Collectors.groupingBy(o -> o, Collectors.counting()));
    assertTrue(issuers.getOrDefault("Let's Encrypt", 0L) > 100, issuers.toString());
  }

  /** Checked straight from the DER: every subjectAltName of the entry is an iPAddress. */
  private static void assertOnlyIpAddresses(LogEntry e) throws IOException {
    ASN1Primitive der = ASN1Primitive.fromByteArray(e.certOrTbsDer());
    TBSCertificate tbs =
        e.type() == EntryType.PRECERT_ENTRY
            ? TBSCertificate.getInstance(der)
            : Certificate.getInstance(der).getTBSCertificate();
    GeneralName[] san =
        GeneralNames.fromExtensions(tbs.getExtensions(), Extension.subjectAlternativeName)
            .getNames();
    for (GeneralName name : san) {
      assertEquals(GeneralName.iPAddress, name.getTagNo(), "index " + e.index());
    }
  }

  @Test
  void sanDnsNamesWinOverCommonName() throws IOException {
    GeneralNames san =
        new GeneralNames(
            new GeneralName[] {
              new GeneralName(GeneralName.dNSName, "a.example.com"),
              new GeneralName(GeneralName.rfc822Name, "x@example.com"),
              new GeneralName(GeneralName.dNSName, "*.example.org")
            });
    CertNames names = CertNames.extract(precert(tbs("CN=cn.example.com", san)));
    assertEquals(List.of("a.example.com", "*.example.org"), names.dnsNames());
    assertEquals(Optional.empty(), names.commonName());
    assertTrue(names.precert());
  }

  @Test
  void commonNameOnlyWithoutSan() throws IOException {
    CertNames names = CertNames.extract(precert(tbs("CN=cn.example.com", null)));
    assertEquals(List.of(), names.dnsNames());
    assertEquals(Optional.of("cn.example.com"), names.commonName());
  }

  @Test
  void namesAreCapped() throws IOException {
    LogEntry atCap = precert(tbs("CN=x", dnsNames(CertNames.MAX_NAMES)));
    assertEquals(CertNames.MAX_NAMES, CertNames.extract(atCap).dnsNames().size());
    LogEntry over = precert(tbs("CN=x", dnsNames(CertNames.MAX_NAMES + 1)));
    assertEquals(Reason.TOO_MANY_NAMES, reason(over));
  }

  @Test
  void badDerIsRejected() {
    assertEquals(Reason.BAD_DER, reason(precert(new byte[] {0x30, 0x03, 1, 2})));
    assertEquals(Reason.BAD_DER, reason(precert(new byte[] {0x02, 0x01, 0x05})));
    assertEquals(Reason.BAD_DER, reason(precert(new byte[0])));
  }

  @Test
  void deeplyNestedDerIsRejected() {
    // 60 KiB of indefinite-length SEQUENCE headers, under the 64 KiB entry cap.
    byte[] nested = new byte[60_000];
    for (int i = 0; i < nested.length; i += 2) {
      nested[i] = 0x30;
      nested[i + 1] = (byte) 0x80;
    }
    assertEquals(Reason.BAD_DER, reason(precert(nested)));
  }

  private static Reason reason(LogEntry e) {
    return assertThrows(MalformedEntryException.class, () -> CertNames.extract(e)).reason();
  }

  private static LogEntry precert(byte[] der) {
    return new LogEntry(7, 0, EntryType.PRECERT_ENTRY, der, new byte[32], List.of(), new byte[32]);
  }

  private static GeneralNames dnsNames(int count) {
    return new GeneralNames(
        IntStream.range(0, count)
            .mapToObj(i -> new GeneralName(GeneralName.dNSName, "h" + i + ".example.com"))
            .toArray(GeneralName[]::new));
  }

  /** An unsigned TBSCertificate with the given subject and optional subjectAltName. */
  private static byte[] tbs(String subject, @Nullable GeneralNames san) throws IOException {
    AlgorithmIdentifier algorithm = new AlgorithmIdentifier(PKCSObjectIdentifiers.rsaEncryption);
    V3TBSCertificateGenerator gen = new V3TBSCertificateGenerator();
    gen.setSerialNumber(new ASN1Integer(BigInteger.ONE));
    gen.setSignature(algorithm);
    gen.setIssuer(new X500Name("CN=issuer"));
    gen.setSubject(new X500Name(subject));
    gen.setStartDate(Time.getInstance(new DERUTCTime("260101000000Z")));
    gen.setEndDate(Time.getInstance(new DERUTCTime("270101000000Z")));
    gen.setSubjectPublicKeyInfo(
        new SubjectPublicKeyInfo(algorithm, new DERBitString(new DERSequence())));
    if (san != null) {
      ExtensionsGenerator extensions = new ExtensionsGenerator();
      extensions.addExtension(Extension.subjectAlternativeName, false, san);
      gen.setExtensions(extensions.generate());
    }
    TBSCertificate tbs = gen.generateTBSCertificate();
    return tbs.getEncoded("DER");
  }
}
