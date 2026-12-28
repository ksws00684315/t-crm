package com.tcrm.admin.commission.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tcrm.admin.commission.mapper.CommissionItemStateMapper;
import com.tcrm.admin.commission.mapper.PrepayMapper;
import com.tcrm.admin.commission.mapper.WithdrawalMapper;
import org.junit.jupiter.api.Test;

class UnreleasedCommissionServiceTest {
  private final CommissionItemStateMapper states = mock(CommissionItemStateMapper.class);
  private final PrepayMapper prepays = mock(PrepayMapper.class);
  private final WithdrawalMapper withdrawals = mock(WithdrawalMapper.class);
  private final UnreleasedCommissionService service =
      new UnreleasedCommissionService(states, prepays, withdrawals);

  @Test
  void shouldReturnFalse_whenNeitherInFlightWithdrawalNorPrepay() {
    when(withdrawals.existsInFlightByKol(10L)).thenReturn(false);
    when(prepays.existsInFlightByKol(10L)).thenReturn(false);

    assertThat(service.hasInFlightFunds(10L)).isFalse();
  }

  @Test
  void shouldReturnTrue_whenInFlightWithdrawalExists() {
    when(withdrawals.existsInFlightByKol(10L)).thenReturn(true);

    assertThat(service.hasInFlightFunds(10L)).isTrue();
    verify(prepays, never()).existsInFlightByKol(10L);
  }

  @Test
  void shouldReturnTrue_whenUnfinishedPrepayExists() {
    when(withdrawals.existsInFlightByKol(10L)).thenReturn(false);
    when(prepays.existsInFlightByKol(10L)).thenReturn(true);

    assertThat(service.hasInFlightFunds(10L)).isTrue();
  }
}
