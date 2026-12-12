package com.tcrm.admin.integration.service;

import com.tcrm.admin.integration.mapper.WeidianPushInboxMapper;
import com.tcrm.admin.shared.DistributedLocks;
import com.tcrm.admin.shared.TenantScope;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes Weidian push inbox rows after the retention period (ADR-041 §9, task 171). Same shape as
 * {@code OperLogRetentionJob}: one conditional batch per transaction. The inbox lives in the {@code
 * integration} module, so it is cleaned by its own job at the same time as the sync-task cleanup
 * ({@code ProductSyncRetentionJob}).
 */
@Component
public class WeidianPushInboxRetentionJob {
  static final int BATCH_SIZE = 1_000;
  static final int RETENTION_DAYS = 30;
  static final String LOCK = "integration:weidian-push-inbox-retention";
  private static final Logger LOG = LoggerFactory.getLogger(WeidianPushInboxRetentionJob.class);

  private final WeidianPushInboxMapper inboxes;
  private final TransactionTemplate tx;
  private final DistributedLocks locks;
  private final boolean enabled;

  public WeidianPushInboxRetentionJob(
      WeidianPushInboxMapper inboxes,
      PlatformTransactionManager transactions,
      DistributedLocks locks,
      @Value("${crm.weidian-push.enabled:false}") boolean enabled) {
    this.inboxes = inboxes;
    this.locks = locks;
    this.enabled = enabled;
    this.tx = new TransactionTemplate(transactions);
    this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** Every day at 03:35 UTC, together with the sync-task cleanup; off with the push worker. */
  @Scheduled(cron = "0 35 3 * * *", zone = "UTC")
  public void run() throws InterruptedException {
    if (!enabled) {
      return;
    }
    locks.run(LOCK, 0, -1, () -> cleanup(Instant.now()));
  }

  /** Deletes rows received before {@code now} minus the retention. Package-visible for tests. */
  void cleanup(Instant now) {
    Instant cutoff = now.minus(RETENTION_DAYS, ChronoUnit.DAYS);
    long total = 0;
    int deleted;
    do {
      deleted =
          TenantScope.callSystem(
              "delete expired Weidian push inbox rows across companies",
              () -> tx.execute(status -> inboxes.deleteReceivedBefore(cutoff, BATCH_SIZE)));
      total += deleted;
    } while (deleted >= BATCH_SIZE);
    LOG.info(
        "Deleted {} Weidian push inbox rows received before {} ({} days retention)",
        total,
        cutoff,
        RETENTION_DAYS);
  }
}
