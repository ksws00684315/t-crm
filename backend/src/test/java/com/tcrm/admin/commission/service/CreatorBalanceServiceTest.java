package com.tcrm.admin.commission.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tcrm.admin.commission.mapper.CommissionFinanceQueryMapper;
import com.tcrm.admin.commission.mapper.CommissionFinanceQueryMapper.KolMoneyRow;
import com.tcrm.admin.commission.mapper.WithdrawalMapper;
import com.tcrm.admin.commission.mapper.WithdrawalMapper.KolAmountRow;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests of the batch withdrawable balance read (task 183, L-033). */
class CreatorBalanceServiceTest {
  private static final long FIRST = 11L;
  private static final long SECOND = 12L;
  private static final long THIRD = 13L;

  private final CommissionFinanceQueryMapper finance = mock(CommissionFinanceQueryMapper.class);
  private final WithdrawalMapper withdrawals = mock(WithdrawalMapper.class);
  private final WithdrawalFundingSource funding =
      mock(WithdrawalFundingSource.class, CALLS_REAL_METHODS);
  private final CreatorBalanceService service =
      new CreatorBalanceService(finance, withdrawals, funding);

  @Test
  void shouldReturnEmptyMapWithoutQuerying_whenCreatorIdsEmpty() {
    assertThat(service.withdrawableByCreator(List.of())).isEmpty();
    verifyNoInteractions(finance, withdrawals, funding);
  }

  @Test
  void shouldMatchSharedAvailableComputationWithScaleTwo() {
    List<Long> ids = List.of(FIRST, SECOND, THIRD);
    when(finance.walletBalances(ids))
        .thenReturn(
            List.of(
                new KolMoneyRow(FIRST, new BigDecimal("120")),
                new KolMoneyRow(SECOND, new BigDecimal("80.00"))));
    when(withdrawals.sumActiveOccupiedByKol(ids))
        .thenReturn(
            List.of(
                new KolAmountRow(FIRST, new BigDecimal("20.00")),
                new KolAmountRow(SECOND, new BigDecimal("20.00"))));
    doReturn(Map.of(FIRST, new BigDecimal("100.00"), SECOND, new BigDecimal("30.00")))
        .when(funding)
        .allocatableByKol(ids);

    Map<Long, BigDecimal> available = service.withdrawableByCreator(ids);

    // FIRST: min(120.00 - 20.00, 100.00) = 100.00; SECOND: min(80.00 - 20.00, 30.00) = 30.00.
    // THIRD has no wallet record and no rows, so it reads 0.00 rather than being absent or
    // negative.
    assertThat(available).containsOnlyKeys(FIRST, SECOND, THIRD);
    assertThat(available.get(FIRST)).isEqualByComparingTo("100.00");
    assertThat(available.get(FIRST).scale()).isEqualTo(2);
    assertThat(available.get(SECOND)).isEqualByComparingTo("30.00");
    assertThat(available.get(SECOND).scale()).isEqualTo(2);
    assertThat(available.get(THIRD)).isEqualByComparingTo("0.00");
    assertThat(available.get(THIRD).scale()).isEqualTo(2);
  }

  @Test
  void shouldKeepRowsCapAndWalletAfterPrepayDeduction() {
    List<Long> ids = List.of(SECOND, THIRD);
    // Prepay deductions are already posted to the wallet balance; pending deductions are a display
    // figure and do not enter the L-033 available computation. SECOND's balance is 50.00 after a
    // deduction while its released rows still fund 90.00, so the wallet remainder binds.
    when(finance.walletBalances(ids))
        .thenReturn(List.of(new KolMoneyRow(SECOND, new BigDecimal("50.00"))));
    when(withdrawals.sumActiveOccupiedByKol(ids)).thenReturn(List.of());
    doReturn(Map.of(SECOND, new BigDecimal("90.00"))).when(funding).allocatableByKol(ids);

    Map<Long, BigDecimal> available = service.withdrawableByCreator(ids);

    assertThat(available.get(SECOND)).isEqualByComparingTo("50.00");
    assertThat(available.get(SECOND).scale()).isEqualTo(2);
    assertThat(available.get(THIRD)).isEqualByComparingTo("0.00");
    assertThat(available.get(THIRD).scale()).isEqualTo(2);
    verify(finance, never()).pendingDeductions(anyCollection());
  }
}
