package com.tcrm.admin.order.api;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;

/**
 * Read-only per-item commission view for the creator portal (task 62, design §6.3 / ADR-032
 * appendix B). Port owned by the {@code order} module and implemented by {@code commission}: the
 * order module never depends on commission classes, so the module graph stays acyclic. The caller
 * runs inside the company tenant scope; {@code kolId} is the logged-in creator.
 */
public interface CommissionOrderStateApi {
  /** Creator line states, appendix B ladder order. Task 63 adds the occupation-based ones. */
  String STATUS_WITHDRAWING = "WITHDRAWING";

  String STATUS_WITHDRAWABLE = "WITHDRAWABLE";
  String STATUS_FROZEN = "FROZEN";
  String STATUS_WITHDRAWN = "WITHDRAWN";

  /** Unverified line (pending verification). */
  String STATUS_INVALID = "INVALID";

  /** Verified line with zero commission, e.g. a fully refunded order (task 81 PR review). */
  String STATUS_NO_COMMISSION = "NO_COMMISSION";

  /** All accepted settlementStatus filter values. */
  Collection<String> STATUS_VALUES =
      List.of(
          STATUS_WITHDRAWING,
          STATUS_WITHDRAWABLE,
          STATUS_FROZEN,
          STATUS_WITHDRAWN,
          STATUS_INVALID,
          STATUS_NO_COMMISSION);

  /**
   * Line states of the creator's item lines among {@code orderItemIds}; unknown ids are skipped.
   * Lines without a commission snapshot count as {@code INVALID}.
   */
  List<ItemCommissionStateDTO> listByOrderItemIds(long kolId, Collection<Long> orderItemIds);

  /** Line states of every live commission snapshot of the creator under the given orders. */
  List<ItemCommissionStateDTO> listByKolAndOrderIds(long kolId, Collection<Long> orderIds);

  /** Line states of all live commission snapshots of the creator (workbench totals). */
  List<ItemCommissionStateDTO> listByKol(long kolId);

  /**
   * One line's commission view.
   *
   * @param orderId owning order id
   * @param orderItemId order item line id
   * @param settlementStatus appendix B line status; {@code INVALID} when unverified, {@code
   *     NO_COMMISSION} when verified with zero commission
   * @param rateSnapshot pay-time rate of the latest revision; null when never accrued
   * @param commissionAmount accrued net commission; null when unverified
   * @param releasedAmount already released into the wallet; null when unverified. Frozen =
   *     commissionAmount − releasedAmount.
   * @param afterSales open after-sales blocks use of the commission while retaining accrual
   * @param paidAmount amount funded by paid withdrawal allocations
   * @param pendingAmount amount reserved by pending withdrawal allocations
   * @param commissionBase the verified net commissionable amount from the order-item snapshot
   */
  record ItemCommissionStateDTO(
      long orderId,
      long orderItemId,
      String settlementStatus,
      BigDecimal rateSnapshot,
      BigDecimal commissionAmount,
      BigDecimal releasedAmount,
      boolean afterSales,
      BigDecimal commissionBase,
      BigDecimal paidAmount,
      BigDecimal pendingAmount) {
    public ItemCommissionStateDTO(
        long orderId,
        long orderItemId,
        String settlementStatus,
        BigDecimal rateSnapshot,
        BigDecimal commissionAmount,
        BigDecimal releasedAmount,
        boolean afterSales) {
      this(
          orderId,
          orderItemId,
          settlementStatus,
          rateSnapshot,
          commissionAmount,
          releasedAmount,
          afterSales,
          null);
    }

    public ItemCommissionStateDTO(
        long orderId,
        long orderItemId,
        String settlementStatus,
        BigDecimal rateSnapshot,
        BigDecimal commissionAmount,
        BigDecimal releasedAmount,
        boolean afterSales,
        BigDecimal commissionBase) {
      this(
          orderId,
          orderItemId,
          settlementStatus,
          rateSnapshot,
          commissionAmount,
          releasedAmount,
          afterSales,
          commissionBase,
          BigDecimal.ZERO,
          BigDecimal.ZERO);
    }
  }
}
