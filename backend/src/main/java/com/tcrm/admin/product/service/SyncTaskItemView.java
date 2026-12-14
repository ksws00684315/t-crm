package com.tcrm.admin.product.service;

import java.time.Instant;

/**
 * One detail of a sync task (design §6.2): target type, creator, shop, target Weidian item, status,
 * attempts, failure reason and the terminal time. {@code remark} explains a success that needs
 * attention.
 */
public record SyncTaskItemView(
    Long id,
    String targetType,
    Long kolId,
    String kolCode,
    String kolName,
    Long shopId,
    String shopName,
    String weidianItemId,
    String status,
    int attempts,
    String errorMessage,
    String remark,
    Instant startedAt,
    Instant finishedAt) {}
