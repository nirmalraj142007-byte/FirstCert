package firstcert.ct;

/** A data-tile entry (or a certificate inside one) that cannot be decoded. */
public final class MalformedEntryException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Why the entry was rejected. */
  public enum Reason {
    /** The tile ends inside the entry. */
    TRUNCATED,
    /** entry_type is neither x509_entry(0) nor precert_entry(1). */
    BAD_ENTRY_TYPE,
    /** The entry is over the 64 KiB cap. */
    OVERSIZED,
    /** A length field is invalid (empty certificate, chain not a multiple of 32). */
    BAD_LENGTH,
    /** The entry frames correctly but its certificate DER does not parse (dedupe only). */
    BAD_CERTIFICATE,
    /** The certificate or TBSCertificate DER does not parse (name extraction). */
    BAD_DER,
    /** The certificate has more than {@link CertNames#MAX_NAMES} dNSNames. */
    TOO_MANY_NAMES
  }

  private final Reason reason;
  private final int offset;

  public MalformedEntryException(Reason reason, int offset, String message) {
    super(reason + " at offset " + offset + ": " + message);
    this.reason = reason;
    this.offset = offset;
  }

  public MalformedEntryException(Reason reason, String message, Throwable cause) {
    super(reason + ": " + message, cause);
    this.reason = reason;
    this.offset = -1;
  }

  public Reason reason() {
    return reason;
  }

  /** Byte offset in the tile, or -1 when not applicable. */
  public int offset() {
    return offset;
  }
}
