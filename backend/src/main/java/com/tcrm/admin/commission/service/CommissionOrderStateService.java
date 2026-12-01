package com.tcrm.admin.commission.service;

import com.tcrm.admin.commission.mapper.CommissionItemRevisionMapper;
import com.tcrm.admin.commission.mapper.CommissionItemStateMapper;
import com.tcrm.admin.commission.mapper.WithdrawalMapper;
import com.tcrm.admin.commission.mapper.WithdrawalMapper.OccupationRow;
import com.tcrm.admin.commission.model.CommissionItemRevisionDO;
import com.tcrm.admin.commission.model.CommissionItemStateDO;
import com.tcrm.admin.order.api.CommissionOrderStateApi;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creator-portal commission view of order lines (task 62, design §6.3). Implements the {@code
 * order} module's port so the dependency direction stays commission → order.api. Occupation-based
 * states ({@code WITHDRAWING}, {@code WITHDRAWN}) land with task 63's allocation table.
 */
@Service
public class CommissionOrderStateService implements CommissionOrderStateApi {
  private final CommissionItemStateMapper states;
  private final CommissionItemRevisionMapper revisions;
  private final WithdrawalMapper withdrawals;

  public CommissionOrderStateService(
      CommissionItemStateMapper states,
      CommissionItemRevisionMapper revisions,
      WithdrawalMapper withdrawals) {
    this.states = states;
    this.revisions = revisions;
    this.withdrawals = withdrawals;
  }

  @Override
  @Transactional(readOnly = true)
  public List<ItemCommissionStateDTO> listByOrderItemIds(
      long kolId, Collection<Long> orderItemIds) {
    if (orderItemIds == null || orderItemIds.isEmpty()) {
      return List.of();
    }
    return toDtos(kolId, states.listByOrderItemIds(orderItemIds));
  }

  @Override
  @Transactional(readOnly = true)
  public List<ItemCommissionStateDTO> listByKolAndOrderIds(long kolId, Collection<Long> orderIds) {
    if (orderIds == null || orderIds.isEmpty()) {
      return List.of();
    }
    return toDtos(kolId, states.listByOrderIds(orderIds));
  }

  @Override
  @Transactional(readOnly = true)
  public List<ItemCommissionStateDTO> listByKol(long kolId) {
    return toDtos(kolId, states.listByKol(kolId));
  }

  private List<ItemCommissionStateDTO> toDtos(long kolId, List<CommissionItemStateDO> rows) {
    List<CommissionItemStateDO> own =
        rows.stream().filter(row -> kolId == nz(row.getKolId())).toList();
    Map<Long, BigDecimal> rates = latestRates(own);
    Map<Long, Funding> fundingByItem = fundingByItem(kolId, own);
    List<ItemCommissionStateDTO> result = new ArrayList<>(own.size());
    for (CommissionItemStateDO row : own) {
      result.add(
          toDto(
              row,
              rates.get(row.getId()),
              fundingByItem.getOrDefault(row.getOrderItemId(), Funding.NONE)));
    }
    return result;
  }

  private record Funding(BigDecimal paid, BigDecimal pending) {
    private static final Funding NONE = new Funding(BigDecimal.ZERO, BigDecimal.ZERO);

    private Funding add(Funding other) {
      return new Funding(paid.add(other.paid), pending.add(other.pending));
    }
  }

  private Map<Long, Funding> fundingByItem(long kolId, List<CommissionItemStateDO> rows) {
    Map<Long, Funding> result = new HashMap<>();
    if (rows.isEmpty()) {
      return result;
    }
    for (OccupationRow row : withdrawals.listOccupationsByKol(kolId)) {
      BigDecimal amount = money(row.occupiedCny());
      Funding funding =
          "PAID".equals(row.status())
              ? new Funding(amount, BigDecimal.ZERO)
              : new Funding(BigDecimal.ZERO, amount);
      result.merge(row.orderItemId(), funding, Funding::add);
    }
    return result;
  }

  private Map<Long, BigDecimal> latestRates(List<CommissionItemStateDO> rows) {
    Map<Long, BigDecimal> rates = new HashMap<>();
    if (rows.isEmpty()) {
      return rates;
    }
    for (CommissionItemRevisionDO revision :
        revisions.listLatestByItemStateIds(
            rows.stream().map(CommissionItemStateDO::getId).toList())) {
      rates.put(revision.getItemStateId(), revision.getRate());
    }
    return rates;
  }

  private ItemCommissionStateDTO toDto(
      CommissionItemStateDO row, BigDecimal rate, Funding funding) {
    BigDecimal commissionAmount = null;
    BigDecimal releasedAmount = null;
    String status = STATUS_INVALID;
    if (Boolean.TRUE.equals(row.getVerified())) {
      BigDecimal accrued =
          row.getAccruedCommissionCny() == null ? BigDecimal.ZERO : row.getAccruedCommissionCny();
      BigDecimal released =
          row.getReleasedCommissionCny() == null ? BigDecimal.ZERO : row.getReleasedCommissionCny();
      commissionAmount = accrued;
      releasedAmount = released;
      // The withdrawal occupation (task 63) outranks the release ladder: an occupied line is
      // WITHDRAWING until its application is paid, then WITHDRAWN.
      if (funding.paid().signum() > 0) {
        status = STATUS_WITHDRAWN;
      } else if (funding.pending().signum() > 0) {
        status = STATUS_WITHDRAWING;
      } else if (Boolean.TRUE.equals(row.getAfterSales())) {
        // An unconcluded refund keeps the line frozen even when it was released before (task 81
        // PR review, 2026-10-30): the line cannot be withdrawn while the refund is open. Checked
        // before the zero case since task 113: an unreleased line counts 0 only until the refund
        // concludes, which is not "no commission".
        status = STATUS_FROZEN;
      } else if (accrued.compareTo(BigDecimal.ZERO) == 0) {
        // Verified with nothing to pay out, e.g. fully refunded (task 81 PR review, 2026-10-30).
        status = STATUS_NO_COMMISSION;
      } else if (released.compareTo(BigDecimal.ZERO) > 0) {
        status = STATUS_WITHDRAWABLE;
      } else {
        status = STATUS_FROZEN;
      }
    }
    return new ItemCommissionStateDTO(
        nz(row.getOrderId()),
        nz(row.getOrderItemId()),
        status,
        rate,
        commissionAmount,
        releasedAmount,
        Boolean.TRUE.equals(row.getAfterSales()),
        commissionAmount == null ? null : CommissionSettlementRules.commissionable(row),
        funding.paid(),
        funding.pending());
  }

  private static BigDecimal money(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }

  private static long nz(Long value) {
    return value == null ? 0L : value;
  }
}
