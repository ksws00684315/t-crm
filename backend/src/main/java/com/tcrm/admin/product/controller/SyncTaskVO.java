package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.ProductSkuDTO;
import com.tcrm.admin.product.service.SyncTaskView;
import java.time.Instant;
import java.util.List;

/** One sync task of a source product (design §6.2). */
public record SyncTaskVO(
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
  static SyncTaskVO from(SyncTaskView view) {
    return new SyncTaskVO(
        view.id(),
        view.productId(),
        view.triggerType(),
        view.basedOnRevision(),
        view.status(),
        view.totalCount(),
        view.successCount(),
        view.failCount(),
        view.skipCount(),
        view.createTime(),
        view.startedAt(),
        view.finishedAt(),
        view.errorMessage());
  }

  /** System values versus Weidian values on the synchronised fields (design §6.2 example). */
  public record Conflict(Side system, Side weidian) {}

  public record Side(
      String name,
      List<String> images,
      String price,
      Integer stock,
      Integer status,
      List<Sku> skus) {}

  public record Sku(List<ProductSkuDTO.AttrValue> attrValues, String price, Integer stock) {
    static Sku from(SyncTaskView.Sku sku) {
      return new Sku(sku.attrValues(), sku.price(), sku.stock());
    }
  }

  static Conflict conflict(SyncTaskView.Conflict conflict) {
    if (conflict == null) {
      return null;
    }
    return new Conflict(side(conflict.system()), side(conflict.weidian()));
  }

  private static Side side(SyncTaskView.Side side) {
    return new Side(
        side.name(),
        side.images(),
        side.price(),
        side.stock(),
        side.status(),
        side.skus().stream().map(Sku::from).toList());
  }
}
