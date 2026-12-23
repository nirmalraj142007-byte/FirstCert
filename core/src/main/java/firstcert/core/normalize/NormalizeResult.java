package firstcert.core.normalize;

/** The outcome of normalizing one certificate name. */
public sealed interface NormalizeResult permits Normalized, Rejected {}
