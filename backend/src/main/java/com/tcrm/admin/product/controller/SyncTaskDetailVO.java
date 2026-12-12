package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.SyncTaskView;
import java.time.Instant;

/**
 * Task detail (design §6.2): the task fields plus {@code conflict} while it waits for a decision.
 */
public record SyncTaskDetailVO(
    Long id,
    Long productId,
    String triggerType,
    Long basedOnRevision,
    String status,
    int totalCount,
    int successCount,
    int failCount,
    int skipCount,
    Instant createTime,
    Instant startedAt,
    Instant finishedAt,
    String errorMessage,
    SyncTaskVO.Conflict conflict) {
  static SyncTaskDetailVO from(SyncTaskView.Detail detail) {
    SyncTaskView task = detail.task();
    return new SyncTaskDetailVO(
        task.id(),
        task.productId(),
        task.triggerType(),
        task.basedOnRevision(),
        task.status(),
        task.totalCount(),
        task.successCount(),
        task.failCount(),
        task.skipCount(),
        task.createTime(),
        task.startedAt(),
        task.finishedAt(),
        task.errorMessage(),
        SyncTaskVO.conflict(detail.conflict()));
  }
}
