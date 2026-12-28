package com.tcrm.admin.commission.service;

import com.tcrm.admin.commission.mapper.CommissionItemStateMapper;
import com.tcrm.admin.commission.mapper.PrepayMapper;
import com.tcrm.admin.commission.mapper.WithdrawalMapper;
import com.tcrm.admin.shared.api.UnreleasedCommissionApi;
import org.springframework.stereotype.Service;

/** {@link UnreleasedCommissionApi} on the live commission item-state snapshots (task 163). */
@Service
public class UnreleasedCommissionService implements UnreleasedCommissionApi {
  private final CommissionItemStateMapper states;
  private final PrepayMapper prepays;
  private final WithdrawalMapper withdrawals;

  public UnreleasedCommissionService(
      CommissionItemStateMapper states, PrepayMapper prepays, WithdrawalMapper withdrawals) {
    this.states = states;
    this.prepays = prepays;
    this.withdrawals = withdrawals;
  }

  @Override
  public boolean hasUnreleasedCommission(long kolId) {
    return states.countUnreleasedByKol(kolId) > 0;
  }

  @Override
  public boolean hasInFlightFunds(long kolId) {
    return withdrawals.existsInFlightByKol(kolId) || prepays.existsInFlightByKol(kolId);
  }
}
