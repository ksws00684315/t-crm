package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskMapper;
import com.tcrm.admin.product.model.JsonbStringTypeHandler;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import com.tcrm.admin.product.model.ProductSyncTaskDO;
import com.tcrm.admin.product.model.ProductSyncTaskItemDO;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Task and detail bookkeeping of the source-product sync (ADR-041 §3, §4). Callers must hold the
 * product's sync-state row lock ({@code ProductSyncStateMapper.lockByProduct}) while creating or
 * finishing a task: creation, revision bookkeeping and the auto-continuation then serialise per
 * product, and the partial unique index on unfinished tasks is never raced.
 */
@Component
class ProductSyncTasks {
  static final String SOURCE = "SOURCE";
  static final String COPY = "COPY";

  static final String TASK_PENDING = "pending";
  static final String TASK_PROCESSING = "processing";
  static final String TASK_COMPLETED = "completed";
  static final String TASK_PARTIAL_FAILED = "partial_failed";
  static final String TASK_FAILED = "failed";
  static final String TASK_CONFLICT = "conflict";

  static final String ITEM_PENDING = "pending";
  static final String ITEM_PROCESSING = "processing";
  static final String ITEM_SUCCESS = "success";
  static final String ITEM_FAILED = "failed";
  static final String ITEM_SKIPPED = "skipped";

  static final String SYSTEM_EDIT = "SYSTEM_EDIT";
  static final String DETAIL_CHANGE = "DETAIL_CHANGE";
  static final String WEIDIAN_CHANGE = "WEIDIAN_CHANGE";
  static final String REFRESH = "REFRESH";
  static final String MANUAL = "MANUAL";

  static final String SYNCED = "SYNCED";
  static final String PENDING = "PENDING";
  static final String SYNCING = "SYNCING";
  static final String PARTIAL_FAILED = "PARTIAL_FAILED";
  static final String FAILED = "FAILED";
  static final String CONFLICT = "CONFLICT";

  private static final int ERROR_MAX = 500;

  private final ProductSyncTaskMapper tasks;
  private final ProductSyncTaskItemMapper items;
  private final ProductSyncStateMapper states;
  private final KolItemMapper kolItems;

  ProductSyncTasks(
      ProductSyncTaskMapper tasks,
      ProductSyncTaskItemMapper items,
      ProductSyncStateMapper states,
      KolItemMapper kolItems) {
    this.tasks = tasks;
    this.items = items;
    this.states = states;
    this.kolItems = kolItems;
  }

  /** Id of the product's unfinished task, or null. */
  Long activeTaskId(Long productId) {
    ProductSyncTaskDO task =
        tasks.selectOne(
            new LambdaQueryWrapper<ProductSyncTaskDO>()
                .eq(ProductSyncTaskDO::getProductId, productId)
                .in(ProductSyncTaskDO::getStatus, List.of(TASK_PENDING, TASK_PROCESSING))
                .last("LIMIT 1"));
    return task == null ? null : task.getId();
  }

  /** An unfinished task means the product's worker round has not finished yet (409). */
  void requireNoActiveTask(Long productId) {
    if (activeTaskId(productId) != null) {
      throw new BusinessException(ErrorCode.PRODUCT_SYNC_RUNNING);
    }
  }

  boolean inConflict(ProductSyncStateDO state) {
    return state != null && CONFLICT.equals(state.getSyncStatus());
  }

  /** Valid copies: mappings of the product without an end time (ADR-041 §1). */
  List<KolItemDO> currentCopies(Long productId) {
    if (kolItems.registryEnabled()) {
      return kolItems.verifiedCopies(productId);
    }
    return kolItems.selectList(
        new LambdaQueryWrapper<KolItemDO>()
            .eq(KolItemDO::getProductId, productId)
            .isNull(KolItemDO::getValidTo)
            .orderByAsc(KolItemDO::getId));
  }

  /**
   * Creates the task the current revisions call for: the source detail when {@code
   * source_synced_revision} is behind, one detail per valid copy when {@code copy_synced_revision}
   * is behind. Nothing happens when both are current, a task is unfinished or the product is in
   * conflict; with no copies to push the copy revision advances directly (ADR-041 §3).
   */
  Optional<Long> createForRevision(
      ProductDO product, ProductSyncStateDO state, long revision, String trigger) {
    if (inConflict(state) || activeTaskId(product.getId()) != null) {
      return Optional.empty();
    }
    boolean sourceBehind = value(state.getSourceSyncedRevision()) < revision;
    boolean copiesBehind = value(state.getCopySyncedRevision()) < revision;
    if (!sourceBehind && !copiesBehind) {
      return Optional.empty();
    }
    List<KolItemDO> copies = currentCopies(product.getId());
    if (!sourceBehind && copies.isEmpty()) {
      states.update(
          null,
          new LambdaUpdateWrapper<ProductSyncStateDO>()
              .eq(ProductSyncStateDO::getProductId, product.getId())
              .set(ProductSyncStateDO::getCopySyncedRevision, revision)
              .set(ProductSyncStateDO::getCopyTotal, 0)
              .set(ProductSyncStateDO::getUpdateTime, Instant.now()));
      state.setCopySyncedRevision(revision);
      state.setCopyTotal(0);
      return Optional.empty();
    }
    return Optional.of(
        create(product, revision, trigger, sourceBehind, copiesBehind ? copies : List.of()));
  }

  /**
   * Inserts one task with its details and marks the product as syncing. Must run inside the
   * caller's transaction while it holds the state row lock.
   *
   * @param copies copy targets; the source detail is added when {@code includeSource}
   */
  Long create(
      ProductDO product,
      long revision,
      String trigger,
      boolean includeSource,
      List<KolItemDO> copies) {
    Instant now = Instant.now();
    int total = (includeSource ? 1 : 0) + copies.size();
    ProductSyncTaskDO task = new ProductSyncTaskDO();
    task.setTenantId(product.getTenantId());
    task.setProductId(product.getId());
    task.setTriggerType(trigger);
    task.setBasedOnRevision(revision);
    task.setIncludeSource(includeSource);
    task.setStatus(TASK_PENDING);
    task.setTotalCount(total);
    task.setSuccessCount(0);
    task.setFailCount(0);
    task.setSkipCount(0);
    task.setCreateTime(now);
    task.setUpdateTime(now);
    tasks.insert(task);
    if (includeSource) {
      items.insert(
          item(
              product,
              task.getId(),
              SOURCE,
              null,
              null,
              product.getShopId(),
              product.getWeidianItemId(),
              now));
    }
    for (KolItemDO copy : copies) {
      items.insert(
          item(
              product,
              task.getId(),
              COPY,
              copy.getId(),
              copy.getKolId(),
              copy.getShopId(),
              copy.getWeidianItemId(),
              now));
    }
    states.update(
        null,
        new LambdaUpdateWrapper<ProductSyncStateDO>()
            .eq(ProductSyncStateDO::getProductId, product.getId())
            .set(ProductSyncStateDO::getLastTaskId, task.getId())
            .set(ProductSyncStateDO::getCopyTotal, kolItems.countCurrentByProduct(product.getId()))
            // A new round starts clean: the previous error and failure count describe the last one.
            .set(ProductSyncStateDO::getCopyFailed, 0)
            .set(ProductSyncStateDO::getLastError, null)
            .set(ProductSyncStateDO::getSyncStatus, SYNCING)
            .set(ProductSyncStateDO::getUpdateTime, now));
    return task.getId();
  }

  private static ProductSyncTaskItemDO item(
      ProductDO product,
      Long taskId,
      String targetType,
      Long kolItemId,
      Long kolId,
      Long shopId,
      String weidianItemId,
      Instant now) {
    ProductSyncTaskItemDO item = new ProductSyncTaskItemDO();
    item.setTenantId(product.getTenantId());
    item.setTaskId(taskId);
    item.setProductId(product.getId());
    item.setTargetType(targetType);
    item.setKolItemId(kolItemId);
    item.setKolId(kolId);
    item.setShopId(shopId);
    item.setWeidianItemId(weidianItemId);
    item.setStatus(ITEM_PENDING);
    item.setAttempts(0);
    item.setNextAttemptAt(now);
    item.setCreateTime(now);
    item.setUpdateTime(now);
    return item;
  }

  /**
   * Records the end of a task: counts, the two synced revisions (ADR-041 §3), the state counters
   * and the next task when the revision moved on during this round. Only a fully completed round
   * continues automatically; a failed or partly failed round waits for the operator's retry.
   */
  void finish(
      ProductDO product,
      ProductSyncStateDO state,
      ProductSyncTaskDO task,
      List<ProductSyncTaskItemDO> items) {
    Instant now = Instant.now();
    int success = count(items, ITEM_SUCCESS);
    int failed = count(items, ITEM_FAILED);
    int skipped = count(items, ITEM_SKIPPED);
    ProductSyncTaskItemDO source =
        items.stream().filter(row -> SOURCE.equals(row.getTargetType())).findFirst().orElse(null);
    List<ProductSyncTaskItemDO> copies =
        items.stream().filter(row -> COPY.equals(row.getTargetType())).toList();
    boolean sourceOk = source == null || ITEM_SUCCESS.equals(source.getStatus());

    long sourceSynced = value(state.getSourceSyncedRevision());
    if (sourceOk && source != null && source.getPushedRevision() != null) {
      sourceSynced = Math.max(sourceSynced, source.getPushedRevision());
    }
    long copySynced = value(state.getCopySyncedRevision());
    boolean copiesSettled =
        copies.stream()
            .allMatch(
                row ->
                    ITEM_SUCCESS.equals(row.getStatus()) || ITEM_SKIPPED.equals(row.getStatus()));
    if (sourceOk && copiesSettled) {
      if (copies.isEmpty()) {
        // Only a product without copies takes the task revision here; a source-only task of a
        // product that has copies (a retry of a failed source, for example) leaves the copy
        // revision alone, because those copies were not pushed by this round (ADR-041 §3).
        if (kolItems.countCurrentByProduct(product.getId()) == 0) {
          copySynced = Math.max(copySynced, value(task.getBasedOnRevision()));
        }
      } else {
        long minimum =
            copies.stream()
                .map(ProductSyncTaskItemDO::getPushedRevision)
                .filter(Objects::nonNull)
                .mapToLong(Long::longValue)
                .min()
                .orElse(value(task.getBasedOnRevision()));
        copySynced = Math.max(copySynced, minimum);
      }
    }

    String status = !sourceOk ? TASK_FAILED : failed > 0 ? TASK_PARTIAL_FAILED : TASK_COMPLETED;
    String error =
        status.equals(TASK_COMPLETED) ? null : truncate(firstFailure(items, sourceOk), ERROR_MAX);
    tasks.update(
        null,
        new LambdaUpdateWrapper<ProductSyncTaskDO>()
            .eq(ProductSyncTaskDO::getId, task.getId())
            .set(ProductSyncTaskDO::getStatus, status)
            .set(ProductSyncTaskDO::getTotalCount, items.size())
            .set(ProductSyncTaskDO::getSuccessCount, success)
            .set(ProductSyncTaskDO::getFailCount, failed)
            .set(ProductSyncTaskDO::getSkipCount, skipped)
            .set(ProductSyncTaskDO::getErrorMessage, error)
            .set(ProductSyncTaskDO::getFinishedAt, now)
            .set(ProductSyncTaskDO::getUpdateTime, now));
    task.setStatus(status);

    String syncStatus =
        status.equals(TASK_COMPLETED)
            ? SYNCED
            : status.equals(TASK_PARTIAL_FAILED) ? PARTIAL_FAILED : FAILED;
    LambdaUpdateWrapper<ProductSyncStateDO> update =
        new LambdaUpdateWrapper<ProductSyncStateDO>()
            .eq(ProductSyncStateDO::getProductId, product.getId())
            .set(ProductSyncStateDO::getSourceSyncedRevision, sourceSynced)
            .set(ProductSyncStateDO::getCopySyncedRevision, copySynced)
            .set(ProductSyncStateDO::getCopyTotal, kolItems.countCurrentByProduct(product.getId()))
            .set(ProductSyncStateDO::getCopyFailed, count(copies, ITEM_FAILED))
            .set(ProductSyncStateDO::getLastTaskId, task.getId())
            .set(ProductSyncStateDO::getSyncStatus, syncStatus)
            .set(ProductSyncStateDO::getLastError, error)
            .set(ProductSyncStateDO::getUpdateTime, now);
    if (status.equals(TASK_COMPLETED)) {
      update.set(ProductSyncStateDO::getLastSyncedAt, now);
    }
    states.update(null, update);
    state.setSourceSyncedRevision(sourceSynced);
    state.setCopySyncedRevision(copySynced);
    state.setSyncStatus(syncStatus);

    if (status.equals(TASK_COMPLETED)) {
      createForRevision(product, state, value(state.getRevision()), task.getTriggerType());
    }
  }

  /**
   * Creates the conflict task of trigger 2 (ADR-041 §6): a Weidian change arrived while the system
   * has unpushed edits. The task has only the source detail, which stores Weidian's current values,
   * and the product leaves the sync flow until the operator decides. Must run under the state row
   * lock.
   *
   * @param revision the product revision the conflict was detected at (the system data is
   *     unchanged)
   * @param weidianSnapshot Weidian's current values as the baseline object
   */
  Long createConflict(
      ProductDO product,
      ProductSyncStateDO state,
      long revision,
      String weidianSnapshot,
      String reason) {
    Instant now = Instant.now();
    ProductSyncTaskDO task = new ProductSyncTaskDO();
    task.setTenantId(product.getTenantId());
    task.setProductId(product.getId());
    task.setTriggerType(WEIDIAN_CHANGE);
    task.setBasedOnRevision(revision);
    task.setIncludeSource(true);
    task.setStatus(TASK_CONFLICT);
    task.setTotalCount(1);
    task.setSuccessCount(0);
    task.setFailCount(0);
    task.setSkipCount(1);
    task.setCreateTime(now);
    task.setUpdateTime(now);
    task.setStartedAt(now);
    task.setFinishedAt(now);
    task.setErrorMessage(truncate(reason, ERROR_MAX));
    tasks.insert(task);
    ProductSyncTaskItemDO source =
        item(
            product,
            task.getId(),
            SOURCE,
            null,
            null,
            product.getShopId(),
            product.getWeidianItemId(),
            now);
    source.setStatus(ITEM_SKIPPED);
    source.setRemark("检测到双向冲突，未推送");
    source.setRemoteSnapshot(weidianSnapshot);
    source.setFinishedAt(now);
    items.insert(source);
    states.update(
        null,
        new LambdaUpdateWrapper<ProductSyncStateDO>()
            .eq(ProductSyncStateDO::getProductId, product.getId())
            .set(ProductSyncStateDO::getSyncStatus, CONFLICT)
            .set(ProductSyncStateDO::getLastTaskId, task.getId())
            .set(ProductSyncStateDO::getCopyFailed, 0)
            .set(ProductSyncStateDO::getLastError, truncate(reason, ERROR_MAX))
            .set(ProductSyncStateDO::getUpdateTime, now));
    state.setSyncStatus(CONFLICT);
    return task.getId();
  }

  /**
   * Turns the round into a conflict (ADR-041 §6): the source detail keeps Weidian's current values,
   * every other detail is skipped and the product leaves the sync flow until the operator decides.
   */
  void markConflict(
      ProductDO product,
      ProductSyncStateDO state,
      ProductSyncTaskDO task,
      List<ProductSyncTaskItemDO> details,
      ProductSyncTaskItemDO source,
      String weidianSnapshot,
      String reason) {
    Instant now = Instant.now();
    // The caller may hold the source detail from an earlier load, so match by id, never by
    // reference: otherwise the source row would miss its remote_snapshot.
    Long sourceId = source == null ? null : source.getId();
    if (sourceId == null) {
      sourceId =
          details.stream()
              .filter(row -> SOURCE.equals(row.getTargetType()))
              .map(ProductSyncTaskItemDO::getId)
              .findFirst()
              .orElse(null);
    }
    for (ProductSyncTaskItemDO row : details) {
      if (terminal(row.getStatus())) {
        continue;
      }
      boolean conflictSource = sourceId != null && sourceId.equals(row.getId());
      LambdaUpdateWrapper<ProductSyncTaskItemDO> update =
          new LambdaUpdateWrapper<ProductSyncTaskItemDO>()
              .eq(ProductSyncTaskItemDO::getId, row.getId())
              .in(ProductSyncTaskItemDO::getStatus, List.of(ITEM_PENDING, ITEM_PROCESSING))
              .set(ProductSyncTaskItemDO::getStatus, ITEM_SKIPPED)
              .set(ProductSyncTaskItemDO::getRemark, conflictSource ? "检测到双向冲突，未推送" : "源商品存在冲突，未处理")
              .set(ProductSyncTaskItemDO::getFinishedAt, now)
              .set(ProductSyncTaskItemDO::getUpdateTime, now);
      if (conflictSource) {
        update.set(
            ProductSyncTaskItemDO::getRemoteSnapshot,
            weidianSnapshot,
            "typeHandler=" + JsonbStringTypeHandler.class.getName());
      }
      items.update(null, update);
    }
    tasks.update(
        null,
        new LambdaUpdateWrapper<ProductSyncTaskDO>()
            .eq(ProductSyncTaskDO::getId, task.getId())
            .set(ProductSyncTaskDO::getStatus, TASK_CONFLICT)
            .set(ProductSyncTaskDO::getSuccessCount, 0)
            .set(ProductSyncTaskDO::getFailCount, 0)
            .set(ProductSyncTaskDO::getSkipCount, details.size())
            .set(ProductSyncTaskDO::getErrorMessage, truncate(reason, ERROR_MAX))
            .set(ProductSyncTaskDO::getFinishedAt, now)
            .set(ProductSyncTaskDO::getUpdateTime, now));
    states.update(
        null,
        new LambdaUpdateWrapper<ProductSyncStateDO>()
            .eq(ProductSyncStateDO::getProductId, product.getId())
            .set(ProductSyncStateDO::getSyncStatus, CONFLICT)
            .set(ProductSyncStateDO::getLastTaskId, task.getId())
            .set(ProductSyncStateDO::getCopyFailed, 0)
            .set(ProductSyncStateDO::getLastError, truncate(reason, ERROR_MAX))
            .set(ProductSyncStateDO::getUpdateTime, now));
    state.setSyncStatus(CONFLICT);
  }

  static boolean terminal(String status) {
    return ITEM_SUCCESS.equals(status) || ITEM_FAILED.equals(status) || ITEM_SKIPPED.equals(status);
  }

  static String truncate(String value, int max) {
    if (value == null) {
      return null;
    }
    return value.length() <= max ? value : value.substring(0, max);
  }

  private static int count(List<ProductSyncTaskItemDO> items, String status) {
    return (int) items.stream().filter(row -> status.equals(row.getStatus())).count();
  }

  private static String firstFailure(List<ProductSyncTaskItemDO> items, boolean sourceOk) {
    return items.stream()
        .filter(row -> ITEM_FAILED.equals(row.getStatus()))
        .filter(
            row ->
                !sourceOk || !SOURCE.equals(row.getTargetType()) || row.getErrorMessage() != null)
        .map(ProductSyncTaskItemDO::getErrorMessage)
        .filter(Objects::nonNull)
        .findFirst()
        .orElse(sourceOk ? "副本同步失败" : "源商品同步失败");
  }

  private static long value(Long number) {
    return number == null ? 0L : number;
  }
}
