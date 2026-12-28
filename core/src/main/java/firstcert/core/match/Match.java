package firstcert.core.match;

/**
 * One brand found in a name. Label and span refer to the name's skeleton.
 *
 * @param brandId id of the brand in the watchlist
 * @param labelIndex position of the label in the skeleton, 0 = leftmost
 * @param start first matched character of the label
 * @param end one past the last matched character; a TYPO spans the whole token, an APPROX the part
 *     of the label that resembles the brand
 * @param type how the brand was found
 * @param distance number of edits, 0 for {@link MatchType#EXACT}
 */
public record Match(
    int brandId, int labelIndex, int start, int end, MatchType type, int distance) {}
