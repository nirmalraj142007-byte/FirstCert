package firstcert.core.normalize;

/** A name that cannot be matched. */
public record Rejected(RejectReason reason, String detail) implements NormalizeResult {}
