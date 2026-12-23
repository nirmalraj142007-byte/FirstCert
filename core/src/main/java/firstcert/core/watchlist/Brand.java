package firstcert.core.watchlist;

/**
 * One protected brand.
 *
 * @param id position in the watchlist, from 0
 * @param label the registrable label, e.g. {@code paypal}
 * @param trancoRank best rank of a domain with this label in the Tranco list
 * @param tier the smallest of 100, 1000, 10000, 200000 that holds the 1-based position
 */
public record Brand(int id, String label, int trancoRank, int tier) {}
