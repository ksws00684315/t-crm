package com.tcrm.admin.commission.api;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;

/** Read-only account-level withdrawable balances exposed to other modules (task 183). */
public interface CreatorBalanceApi {
  /**
   * Current account-level withdrawable balance in CNY (scale 2) per creator (L-033, task 183).
   *
   * <p>Reuses the shared available computation: wallet balance minus in-flight withdrawal
   * occupations, capped by the released and unoccupied order item rows. The caller's company scope
   * limits the rows read. Creators without wallet records read as {@code 0.00}; an empty input
   * returns an empty map without querying.
   *
   * @param creatorIds creator ids of the current page, already filtered by company and ownership
   * @return withdrawable balance per requested creator, scale 2
   */
  Map<Long, BigDecimal> withdrawableByCreator(Collection<Long> creatorIds);
}
