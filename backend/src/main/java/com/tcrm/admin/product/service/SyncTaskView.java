package com.tcrm.admin.product.service;

import java.time.Instant;
import java.util.List;

/**
 * One sync task as shown by the task history and the task detail (design §6.2). Counts are JSON
 * numbers; ids and times stay strings/instants at the controller.
 */
public record SyncTaskView(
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
    String errorMessage) {

  /** Task detail: the task plus the system/Weidian comparison while it waits for a decision. */
  public record Detail(SyncTaskView task, Conflict conflict) {}

  /** System values versus Weidian values on the synchronised fields (design §6.2 example). */
  public record Conflict(Side system, Side weidian) {}

  public record Side(
      String name,
      List<String> images,
      String price,
      Integer stock,
      Integer status,
      List<Sku> skus) {}

  public record Sku(List<ProductSkuDTO.AttrValue> attrValues, String price, Integer stock) {}
}
