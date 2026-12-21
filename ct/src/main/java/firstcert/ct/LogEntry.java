package firstcert.ct;

import java.util.List;

/**
 * One decoded data-tile entry.
 *
 * @param certOrTbsDer the certificate for {@code X509_ENTRY}; the TBSCertificate from the
 *     TimestampedEntry for {@code PRECERT_ENTRY}
 * @param issuerKeyHash SHA-256 of the issuer key for precerts, else empty
 * @param chainFingerprints SHA-256 of each submitted chain certificate
 * @param leafHash RFC 6962 leaf hash: SHA-256(0x00 || MerkleTreeLeaf)
 */
// byte[] components are part of the phase-1 interface; equals() compares them by identity.
@SuppressWarnings("ArrayRecordComponent")
public record LogEntry(
    long index,
    long timestampMillis,
    EntryType type,
    byte[] certOrTbsDer,
    byte[] issuerKeyHash,
    List<byte[]> chainFingerprints,
    byte[] leafHash) {}
