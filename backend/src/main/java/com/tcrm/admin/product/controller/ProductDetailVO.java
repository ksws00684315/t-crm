package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.ProductDTO;
import com.tcrm.admin.product.service.ProductRules;
import com.tcrm.admin.product.service.ProductSkuDTO;
import java.time.Instant;
import java.util.List;

/**
 * Product detail (§6.2): every list field plus the SKU list, the baseline flag and the last task
 * outcome. A product without a sync state row is {@code NOT_TRACKED}, has no revision, no baseline
 * and no task.
 */
public record ProductDetailVO(
    Long id,
    String productCode,
    Long shopId,
    String shopName,
    String weidianShopId,
    String weidianItemId,
    String name,
    String category,
    String imageUrl,
    String price,
    String priceCurrency,
    String rate,
    Integer status,
    Instant createTime,
    Instant updateTime,
    List<String> images,
    Integer stock,
    List<ProductSkuDTO> skus,
    Long revision,
    boolean remoteLoaded,
    String syncStatus,
    Integer copyTotal,
    Integer copyFailed,
    Long lastTaskId,
    Instant lastSyncedAt,
    String lastError) {
  static ProductDetailVO from(ProductDTO p) {
    return new ProductDetailVO(
        p.id(),
        p.productCode(),
        p.shopId(),
        p.shopName(),
        p.weidianShopId(),
        p.weidianItemId(),
        p.name(),
        p.category(),
        p.imageUrl(),
        ProductRules.priceText(p.price()),
        p.priceCurrency(),
        ProductRules.rateText(p.rate()),
        p.status(),
        p.createTime(),
        p.updateTime(),
        p.images(),
        p.stock(),
        p.skus(),
        p.revision(),
        p.remoteLoaded(),
        p.syncStatus(),
        p.copyTotal(),
        p.copyFailed(),
        p.lastTaskId(),
        p.lastSyncedAt(),
        p.lastError());
  }
}
