package com.tcrm.admin.product.api;

import java.time.Instant;

/** Shop fields other modules need without depending on the product package internals. */
public record ShopAccessDTO(
    Long id,
    String name,
    String weidianShopId,
    Integer status,
    String shopCode,
    Instant createdAt,
    Instant updatedAt) {
  public ShopAccessDTO(
      Long id,
      String name,
      String weidianShopId,
      Integer status,
      String shopCode,
      Instant createdAt) {
    this(id, name, weidianShopId, status, shopCode, createdAt, null);
  }

  /** XD-General supplies products only. Copied sales belong to the selling shop. */
  public boolean includesSales() {
    return !"1633428415".equals(weidianShopId);
  }

  public ShopAccessDTO(
      Long id, String name, String weidianShopId, Integer status, String shopCode) {
    this(id, name, weidianShopId, status, shopCode, null);
  }
}
