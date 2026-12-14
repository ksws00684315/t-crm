package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.SyncTaskItemView;
import java.time.Instant;

/** One detail of a sync task (design §6.2). */
public record SyncTaskItemVO(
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
    Instant finishedAt) {
  static SyncTaskItemVO from(SyncTaskItemView view) {
    return new SyncTaskItemVO(
        view.id(),
        view.targetType(),
        view.kolId(),
        view.kolCode(),
        view.kolName(),
        view.shopId(),
        view.shopName(),
        view.weidianItemId(),
        view.status(),
        view.attempts(),
        view.errorMessage(),
        view.remark(),
        view.startedAt(),
        view.finishedAt());
  }
}
