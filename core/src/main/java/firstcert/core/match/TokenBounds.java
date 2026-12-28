package firstcert.core.match;

/** Where the words of a label end: at hyphens, digits and the ends of the label. */
public final class TokenBounds {
  private TokenBounds() {}

  /** Whether this character separates words. */
  public static boolean isSeparator(int c) {
    return c == '-' || (c >= '0' && c <= '9');
  }

  /** Whether the part of the label has no letter directly before or after it. */
  public static boolean isWholeToken(String label, int start, int end) {
    return (start == 0 || isSeparator(label.charAt(start - 1)))
        && (end == label.length() || isSeparator(label.charAt(end)));
  }
}
