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

  /**
   * True when the creator has a non-terminal withdrawal application ({@code PENDING_REVIEW}, {@code
   * PENDING_PAYMENT}) or an unfinished prepay application ({@code WAITING_DETAILS}, {@code
   * PENDING_OPERATIONS_REVIEW}, {@code PENDING_FINANCE_REVIEW}, {@code APPROVED}). Used by creator
   * archive deletion to avoid soft-deleting a creator while funds applications are still moving
   * (ADR-043).
   */
  boolean hasInFlightFunds(long kolId);
}
