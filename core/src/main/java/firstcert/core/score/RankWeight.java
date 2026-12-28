package firstcert.core.score;

import firstcert.core.watchlist.Brand;

/** How the popularity of a brand enters the score. The three variants of amendment 2. */
public enum RankWeight {
  /** 1 / log10(rank + offset). */
  V0 {
    @Override
    double of(Brand brand, double rankOffset) {
      return 1 / Math.log10(brand.trancoRank() + rankOffset);
    }
  },
  /** 1 - 0.1 * log10(rank), at least 0.5. */
  V1 {
    @Override
    double of(Brand brand, double rankOffset) {
      return Math.max(0.5, 1 - 0.1 * Math.log10(brand.trancoRank()));
    }
  },
  /** By the tier of the brand in the watchlist. */
  V2 {
    @Override
    double of(Brand brand, double rankOffset) {
      return brand.tier() <= 100
          ? 1.0
          : brand.tier() <= 1_000 ? 0.9 : brand.tier() <= 10_000 ? 0.8 : 0.6;
    }
  };

  /**
   * The weight of a brand.
   *
   * @param rankOffset only for V0
   */
  abstract double of(Brand brand, double rankOffset);
}
