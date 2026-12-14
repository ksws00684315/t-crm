package com.tcrm.admin.product.model;

import java.time.Instant;

public record SyncHistoryRow(
    Long productId,
    String itemId,
    String title,
    Long revision,
    Instant updateTime,
    String source,
    String changedFields,
    Long taskId,
    Instant taskTime,
    String triggerType,
    String status,
    int totalCount,
    int successCount,
    int failCount,
    int skipCount,
    String failure) {}
