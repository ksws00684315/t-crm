package com.tcrm.admin.product.service;

import com.tcrm.admin.product.mapper.ProductSyncTaskItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskMapper;
import com.tcrm.admin.shared.DistributedLocks;
import com.tcrm.admin.shared.TenantScope;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes finished source-product sync tasks and their details after the retention period (ADR-041
 * §9, task 171). Same shape as {@code OperLogRetentionJob}: one conditional batch per transaction
 * until no expired task remains.
 */
@Component
public class ProductSyncRetentionJob {
  static final int BATCH_SIZE = 1_000;
  static final int RETENTION_DAYS = 180;
  static final String LOCK = "product:sync-retention";
  private static final Logger LOG = LoggerFactory.getLogger(ProductSyncRetentionJob.class);

  private final ProductSyncTaskMapper tasks;
  private final ProductSyncTaskItemMapper items;
  private final TransactionTemplate tx;
  private final DistributedLocks locks;
  private final boolean enabled;

  public ProductSyncRetentionJob(
      ProductSyncTaskMapper tasks,
      ProductSyncTaskItemMapper items,
      PlatformTransactionManager transactions,
      DistributedLocks locks,
      @Value("${crm.product-sync.enabled:false}") boolean enabled) {
    this.tasks = tasks;
    this.items = items;
    this.locks = locks;
    this.enabled = enabled;
    this.tx = new TransactionTemplate(transactions);
    this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** Every day at 03:35 UTC, together with the inbox cleanup; off with the sync worker. */
  @Scheduled(cron = "0 35 3 * * *", zone = "UTC")
  public void run() throws InterruptedException {
    if (!enabled) {
      return;
    }
    locks.run(LOCK, 0, -1, () -> cleanup(Instant.now()));
  }

  /**
   * Deletes tasks that finished before {@code now} minus the retention. Package-visible for tests.
   */
  void cleanup(Instant now) {
    Instant cutoff = now.minus(RETENTION_DAYS, ChronoUnit.DAYS);
    long total = 0;
    int deleted;
    do {
      // System scope: the select and both deletes must span every company.
      deleted =
          TenantScope.callSystem(
              "delete expired product sync tasks across companies",
              () -> tx.execute(status -> deleteBatch(cutoff)));
      total += deleted;
    } while (deleted >= BATCH_SIZE);
    LOG.info(
        "Deleted {} product sync tasks finished before {} ({} days retention)",
        total,
        cutoff,
        RETENTION_DAYS);
  }

  private int deleteBatch(Instant cutoff) {
    List<Long> ids = tasks.listExpiredIds(cutoff, BATCH_SIZE);
    if (ids.isEmpty()) {
      return 0;
    }
    items.deleteByTaskIds(ids);
    tasks.deleteTasksByIds(ids);
    return ids.size();
  }
}
