package com.tcrm.admin.shared.api;

/**
 * Read-only commission gate for other backend modules (task 163, owner decision 2026-11-30). Lives
 * in {@code shared.api} because the {@code order} module asks the {@code commission} module, which
 * already consumes {@code order.api}; going through {@code commission.api} would close a module
 * cycle the architecture test forbids.
 */
public interface UnreleasedCommissionApi {
  /**
   * True when the KOL still holds commission that has not been released into the wallet: any live
   * item state with {@code accrued_commission_cny > released_commission_cny}, settled or not.
   */
  boolean hasUnreleasedCommission(long kolId);
}
