package com.tcrm.admin.commission.job;

import com.tcrm.admin.commission.mapper.CommissionWalletMapper;
import com.tcrm.admin.commission.mapper.WithdrawalMapper;
import com.tcrm.admin.shared.DistributedLocks;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.system.api.EnabledTenantApi;
import java.math.BigDecimal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Daily wallet reconciliation (design §9 钱包核对: 余额每天与明细合计核对一次，不一致记 ERROR): the balance must equal
 * the ledger sum, and the in-flight withdrawal occupation (pending review and payment) must sit
 * inside the balance (§4.8.2).
 */
@Component
public class CommissionWalletReconcileJob {
  static final String LOCK = "commission:wallet-reconcile";
  private static final Logger LOG = LoggerFactory.getLogger(CommissionWalletReconcileJob.class);

  private final DistributedLocks locks;
  private final EnabledTenantApi tenants;
  private final CommissionWalletMapper wallets;
  private final WithdrawalMapper withdrawals;

  public CommissionWalletReconcileJob(
      DistributedLocks locks,
      EnabledTenantApi tenants,
      CommissionWalletMapper wallets,
      WithdrawalMapper withdrawals) {
    this.locks = locks;
    this.tenants = tenants;
    this.wallets = wallets;
    this.withdrawals = withdrawals;
  }

  @Scheduled(cron = "0 30 2 * * *", zone = "UTC")
  public void reconcile() throws InterruptedException {
    locks.run(
        LOCK,
        0,
        -1,
        () -> {
          for (Long tenant : tenants.enabledTenantIds()) {
            long tenantId = tenant;
            TenantScope.runCompany(tenantId, this::reconcileCompany);
          }
        });
  }

  private void reconcileCompany() {
    int mismatches = 0;
    for (Long kolId : wallets.listWalletKolIds()) {
      BigDecimal balance = wallets.findBalance(kolId);
      BigDecimal ledger = wallets.sumLedgerCny(kolId);
      if (balance == null || balance.compareTo(ledger == null ? BigDecimal.ZERO : ledger) != 0) {
        LOG.error(
            "wallet balance mismatch: tenant {}, kol {}, balance {}, ledger sum {}",
            TenantScope.companyId(),
            kolId,
            balance,
            ledger);
        mismatches++;
        continue;
      }
      BigDecimal occupied = withdrawals.sumActiveOccupied(kolId);
      // In-flight applications only: a paid one has already left the balance through its
      // COMMISSION_WITHDRAWAL entry (design §4.8.2), so counting it would flag every creator
      // after the first payout. A negative balance on its own is expected (clawback or prepay
      // deduction, task 113); only a live withdrawal on top of the balance needs manual
      // attention, so the comparison runs only when something is occupied (task 123).
      if (occupied.signum() > 0 && occupied.compareTo(balance) > 0) {
        LOG.error(
            "withdrawal occupation exceeds wallet balance: tenant {}, kol {}, balance {},"
                + " in-flight occupation {}",
            TenantScope.companyId(),
            kolId,
            balance,
            occupied);
        mismatches++;
      }
    }
    if (mismatches > 0) {
      LOG.error("wallet reconciliation found {} mismatched creators", mismatches);
    }
  }
}
