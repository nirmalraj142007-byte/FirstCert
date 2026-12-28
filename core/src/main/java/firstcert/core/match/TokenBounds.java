package firstcert.core.match;

/** Where the words of a label end: at hyphens, digits and the ends of the label. */
public final class TokenBounds {
  private TokenBounds() {}

  /** Whether this character separates words. */
  public static boolean isSeparator(int c) {
    return c == '-' || (c >= '0' && c <= '9');
  }
}
