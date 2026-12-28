package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.ProductDTO;
import com.tcrm.admin.product.service.ProductRules;
import java.time.Instant;
import java.util.List;

/**
 * One original product row. {@code price} 2 decimals in {@code priceCurrency} (ISO 4217, ADR-021);
 * {@code rate} 4-decimal fraction, null when unset. {@code minPrice} and {@code maxPrice} are the
 * lowest and highest saved model prices (2 decimals), null when the product has no models or no
 * usable price; only the list fills them. Sync fields come from the state row: {@code syncStatus}
 * is {@code NOT_TRACKED} and {@code revision} null when there is none.
 */
public record ProductVO(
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
    Instant adjustedAt,
    Long salesQuantity,
    List<String> images,
    Long stock,
    Integer modelCount,
    Long revision,
    String syncStatus,
    Integer copyTotal,
    Integer copyFailed,
    Instant lastSyncedAt,
    String lastError,
    String minPrice,
    String maxPrice,
    Integer childCount) {
  static ProductVO from(ProductDTO p) {
    return from(p, null, null);
  }

  static ProductVO from(ProductDTO p, Integer childCount, Instant adjustedAt) {
    return new ProductVO(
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
        adjustedAt,
        p.salesQuantity(),
        p.images(),
        p.totalStock(),
        p.modelCount(),
        p.revision(),
        p.syncStatus(),
        p.copyTotal(),
        p.copyFailed(),
        p.lastSyncedAt(),
        p.lastError(),
        ProductRules.priceText(p.minPrice()),
        ProductRules.priceText(p.maxPrice()),
        childCount);
  }
}
