package com.tcrm.admin.product.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Original product as read for the API. The sync fields come from {@code crm_product_sync_state}; a
 * product without a state row has {@code syncStatus} {@code NOT_TRACKED}, no revision and no
 * baseline. {@code skus} is filled for the detail only.
 */
public record ProductDTO(
    Long id,
    String productCode,
    Long shopId,
    String shopName,
    String weidianShopId,
    String weidianItemId,
    String name,
    String category,
    String imageUrl,
    List<String> images,
    BigDecimal price,
    String priceCurrency,
    BigDecimal rate,
    Integer status,
    Integer stock,
    Long revision,
    boolean remoteLoaded,
    String syncStatus,
    Integer copyTotal,
    Integer copyFailed,
    Long lastTaskId,
    Instant lastSyncedAt,
    String lastError,
    List<ProductSkuDTO> skus,
    Instant createTime,
    Instant updateTime,
    Long salesQuantity,
    Integer modelCount,
    Long totalStock,
    BigDecimal minPrice,
    BigDecimal maxPrice) {}
