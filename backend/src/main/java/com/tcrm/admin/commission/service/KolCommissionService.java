package com.tcrm.admin.commission.service;

import com.tcrm.admin.commission.mapper.CommissionFinanceQueryMapper;
import com.tcrm.admin.commission.mapper.CommissionFinanceQueryMapper.KolMoneyRow;
import com.tcrm.admin.commission.mapper.CommissionItemStateMapper;
import com.tcrm.admin.commission.mapper.CreatorFundFlowMapper;
import com.tcrm.admin.commission.mapper.WithdrawalMapper;
import com.tcrm.admin.shared.PageResult;
import com.tcrm.admin.shared.TenantScope;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creator-facing commission overview and fund records (task 62, requirement 11.02, design §6.3).
 * The KOL identity comes from the login; the available figure is the one 可提现 computation shared
 * with the application check (L-033): wallet money minus occupations, capped by the released rows.
 */
@Service
public class KolCommissionService {
  private final CommissionItemStateMapper states;
  private final CommissionFinanceQueryMapper finance;
  private final WithdrawalMapper withdrawals;
  private final WithdrawalFundingSource funding;
  private final Clock clock;
  private final CreatorFundFlowMapper flows;

  @Autowired
  public KolCommissionService(
      CommissionItemStateMapper states,
      CommissionFinanceQueryMapper finance,
      WithdrawalMapper withdrawals,
      WithdrawalFundingSource funding,
      CreatorFundFlowMapper flows) {
    this(states, finance, withdrawals, funding, flows, Clock.systemUTC());
  }

  KolCommissionService(
      CommissionItemStateMapper states,
      CommissionFinanceQueryMapper finance,
      WithdrawalMapper withdrawals,
      WithdrawalFundingSource funding,
      CreatorFundFlowMapper flows,
      Clock clock) {
    this.states = states;
    this.finance = finance;
    this.withdrawals = withdrawals;
    this.funding = funding;
    this.clock = clock;
    this.flows = flows;
  }

  /** Five-layer money of the overview (amounts scale 2, all plain strings in the VO). */
  public record OverviewMoney(
      BigDecimal estimated,
      BigDecimal frozen,
      BigDecimal available,
      BigDecimal occupied,
      BigDecimal cumulativePaid,
      BigDecimal deducted,
      BigDecimal pendingDeduction,
      BigDecimal prepayPaid,
      BigDecimal paid,
      BigDecimal commissionPaid) {}

  /** Overview payload: {@code income} plus the calculation time. */
  public record Overview(Income income, Instant asOf) {}

  /** Same shape as the admin income metrics (ADR-032 appendix B). */
  public record Income(
      String estimated,
      String frozen,
      String available,
      String occupied,
      String cumulativePaid,
      String deducted,
      String pendingDeduction,
      String prepayPaid,
      String paid,
      String commissionPaid) {}

  /** One withdrawal application or posted order settlement. */
  public record FundRecord(
      long id,
      String type,
      Instant appliedAt,
      String applicationNo,
      String amount,
      String currency,
      String maskedRecipient,
      Instant receivedAt,
      String publicStatus,
      long sourceId,
      String orderNo) {}

  @Transactional(readOnly = true)
  public Overview overview(long tenantId, long kolId) {
    return TenantScope.callCompany(
        tenantId,
        () -> {
          List<Long> ids = List.of(kolId);
          BigDecimal estimated = BigDecimal.ZERO.setScale(2);
          BigDecimal frozen = BigDecimal.ZERO.setScale(2);
          for (var row : states.aggregateByKol(ids)) {
            estimated = row.estimatedCny();
            frozen = row.frozenCny();
          }
          Map<Long, BigDecimal> balances = moneyMap(finance.walletBalances(ids));
          Map<Long, BigDecimal> deducted = moneyMap(finance.recoverySums(ids));
          Map<Long, BigDecimal> pending = moneyMap(finance.pendingDeductions(ids));
          Map<Long, BigDecimal> commissionPaid = moneyMap(finance.withdrawalPaidSums(ids));
          Map<Long, BigDecimal> prepayPaid = prepayMap(finance.prepayPaidSums(ids, null, null));
          // In-flight withdrawals hold the occupied money (task 63)
          BigDecimal occupied = nz(withdrawals.sumActiveOccupied(kolId));
          BigDecimal balance = balances.getOrDefault(kolId, BigDecimal.ZERO.setScale(2));
          BigDecimal commission = commissionPaid.getOrDefault(kolId, BigDecimal.ZERO.setScale(2));
          BigDecimal prepay = prepayPaid.getOrDefault(kolId, BigDecimal.ZERO.setScale(2));
          // 可提现 (L-033): the shared available computation, not the raw wallet remainder.
          BigDecimal available = funding.availableCny(kolId, balance, occupied).setScale(2);
          // Frozen display keeps the equation: blocked released money stays visible as frozen.
          BigDecimal frozenDisplay =
              frozen.add(funding.frozenShortfallCny(kolId, balance, occupied)).setScale(2);
          OverviewMoney money =
              new OverviewMoney(
                  estimated,
                  frozenDisplay,
                  available,
                  occupied,
                  commission.add(prepay),
                  deducted.getOrDefault(kolId, BigDecimal.ZERO.setScale(2)),
                  pending.getOrDefault(kolId, BigDecimal.ZERO.setScale(2)),
                  prepay,
                  commission.add(prepay),
                  commission);
          return new Overview(
              new Income(
                  text(money.estimated()),
                  text(money.frozen()),
                  text(money.available()),
                  text(money.occupied()),
                  text(money.cumulativePaid()),
                  text(money.deducted()),
                  text(money.pendingDeduction()),
                  text(money.prepayPaid()),
                  text(money.paid()),
                  text(money.commissionPaid())),
              clock.instant());
        });
  }

  @Transactional(readOnly = true)
  public PageResult<FundRecord> fundRecords(long tenantId, long kolId, int page, int size) {
    return TenantScope.callCompany(
        tenantId,
        () -> {
          List<FundRecord> all = new ArrayList<>();
          for (var row : withdrawals.listKolWithdrawals(kolId)) {
            if (!"WITHDRAWN".equals(row.status())) all.add(toWithdrawalRecord(row));
          }
          var settlements = flows.settlementPostings(tenantId, kolId, clock.instant());
          boolean walletAvailable =
              settlements.stream().anyMatch(row -> "AVAILABLE".equals(row.status()))
                  && hasWithdrawableBalance(kolId);
          for (var row : settlements) {
            String status =
                !walletAvailable && "AVAILABLE".equals(row.status()) ? "CREDITED" : row.status();
            all.add(
                new FundRecord(
                    row.id(),
                    "SETTLEMENT",
                    row.occurredAt(),
                    null,
                    text(row.amount()),
                    "CNY",
                    null,
                    null,
                    status,
                    row.id(),
                    row.orderNo()));
          }
          all.sort(
              Comparator.comparing(
                      FundRecord::appliedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                  .thenComparing(FundRecord::sourceId, Comparator.reverseOrder())
                  .thenComparing(FundRecord::type));
          long total = all.size();
          int from = (page - 1) * size;
          List<FundRecord> items =
              from >= all.size() ? List.of() : all.subList(from, Math.min(from + size, all.size()));
          return new PageResult<>(items, total, page, size);
        });
  }

  private boolean hasWithdrawableBalance(long kolId) {
    BigDecimal balance = nz(moneyMap(finance.walletBalances(List.of(kolId))).get(kolId));
    BigDecimal occupied = nz(withdrawals.sumActiveOccupied(kolId));
    return funding.availableCny(kolId, balance, occupied).signum() > 0;
  }

  /** One withdrawal application as the creator sees it (masked recipient, real status). */
  private static FundRecord toWithdrawalRecord(WithdrawalMapper.KolWithdrawalFundRow row) {
    return new FundRecord(
        row.withdrawalId(),
        "COMMISSION",
        row.submittedAt(),
        row.applicationNo(),
        row.amountCny().toPlainString(),
        "CNY",
        row.accountMasked(),
        row.paidAt(),
        row.status(),
        row.withdrawalId(),
        null);
  }

  private static BigDecimal nz(BigDecimal value) {
    return value == null ? BigDecimal.ZERO.setScale(2) : value;
  }

  private static String text(BigDecimal value) {
    return value.setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString();
  }

  private static Map<Long, BigDecimal> moneyMap(List<KolMoneyRow> rows) {
    Map<Long, BigDecimal> map = new HashMap<>();
    for (KolMoneyRow row : rows) {
      map.put(row.kolId(), row.amountCny() == null ? BigDecimal.ZERO.setScale(2) : row.amountCny());
    }
    return map;
  }

  private static Map<Long, BigDecimal> prepayMap(
      List<CommissionFinanceQueryMapper.PrepayPaidRow> rows) {
    Map<Long, BigDecimal> map = new HashMap<>();
    for (var row : rows) {
      map.put(row.kolId(), row.amountCny() == null ? BigDecimal.ZERO.setScale(2) : row.amountCny());
    }
    return map;
  }
}
