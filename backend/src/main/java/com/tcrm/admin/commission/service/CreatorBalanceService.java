package com.tcrm.admin.commission.service;

import com.tcrm.admin.commission.api.CreatorBalanceApi;
import com.tcrm.admin.commission.mapper.CommissionFinanceQueryMapper;
import com.tcrm.admin.commission.mapper.CommissionFinanceQueryMapper.KolMoneyRow;
import com.tcrm.admin.commission.mapper.WithdrawalMapper;
import com.tcrm.admin.commission.mapper.WithdrawalMapper.KolAmountRow;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Batch read of current account-level withdrawable balances for creator lists (task 183). */
@Service
public class CreatorBalanceService implements CreatorBalanceApi {
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

  private final CommissionFinanceQueryMapper finance;
  private final WithdrawalMapper withdrawals;
  private final WithdrawalFundingSource funding;

  public CreatorBalanceService(
      CommissionFinanceQueryMapper finance,
      WithdrawalMapper withdrawals,
      WithdrawalFundingSource funding) {
    this.finance = finance;
    this.withdrawals = withdrawals;
    this.funding = funding;
  }

  @Override
  @Transactional(readOnly = true)
  public Map<Long, BigDecimal> withdrawableByCreator(Collection<Long> creatorIds) {
    if (creatorIds == null || creatorIds.isEmpty()) {
      return Map.of();
    }
    List<Long> ids = creatorIds.stream().filter(Objects::nonNull).distinct().toList();
    if (ids.isEmpty()) {
      return Map.of();
    }
    Map<Long, BigDecimal> balances = new HashMap<>();
    for (KolMoneyRow row : finance.walletBalances(ids)) {
      balances.put(row.kolId(), nz(row.amountCny()));
    }
    Map<Long, BigDecimal> occupied = new HashMap<>();
    for (KolAmountRow row : withdrawals.sumActiveOccupiedByKol(ids)) {
      occupied.put(row.kolId(), nz(row.amountCny()));
    }
    // 可提现 (L-033): the one shared available calculation, including the row-level cap.
    Map<Long, BigDecimal> available = funding.availableByKol(ids, balances, occupied);
    Map<Long, BigDecimal> result = new HashMap<>();
    for (Long id : ids) {
      result.put(id, nz(available.get(id)).setScale(2, RoundingMode.HALF_UP));
    }
    return Map.copyOf(result);
  }

  private static BigDecimal nz(BigDecimal value) {
    return value == null ? ZERO : value;
  }
}
