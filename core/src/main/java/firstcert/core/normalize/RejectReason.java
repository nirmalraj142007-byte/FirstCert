package firstcert.core.normalize;

/** Why a name was rejected. */
public enum RejectReason {
  /** Nothing left to normalize. */
  EMPTY,
  /** Over 253 characters. */
  TOO_LONG,
  /** A label is over 63 characters. */
  LABEL_TOO_LONG,
  /** An internationalized label fails UTS #46 processing. */
  INVALID_IDN,
  /** Not a domain name: empty label, space, IP address and the like. */
  INVALID_SYNTAX,
  /** Not under a public suffix, so there is no registrable domain. */
  NO_PUBLIC_SUFFIX
}
