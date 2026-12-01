package com.tcrm.admin.commission.service;

import com.tcrm.admin.commission.mapper.CommissionItemStateMapper;
import com.tcrm.admin.shared.api.UnreleasedCommissionApi;
import org.springframework.stereotype.Service;

/** {@link UnreleasedCommissionApi} on the live commission item-state snapshots (task 163). */
@Service
public class UnreleasedCommissionService implements UnreleasedCommissionApi {
  private final CommissionItemStateMapper states;

  public UnreleasedCommissionService(CommissionItemStateMapper states) {
    this.states = states;
  }

  @Override
  public boolean hasUnreleasedCommission(long kolId) {
    return states.countUnreleasedByKol(kolId) > 0;
  }
}
