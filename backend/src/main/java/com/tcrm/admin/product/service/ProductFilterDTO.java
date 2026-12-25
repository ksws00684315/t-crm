package com.tcrm.admin.product.service;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * List filter. {@code syncStatus} is one of the seven interface values; {@code NOT_TRACKED} means
 * "no sync state row".
 */
public record ProductFilterDTO(
    String keyword,
    Long shopId,
    Integer status,
    String category,
    String syncStatus,
    int page,
    int size,
    String name,
    String itemId,
    LocalDate createdFrom,
    LocalDate createdTo,
    BigDecimal minPrice,
    BigDecimal maxPrice,
    Long minSales,
    Long maxSales,
    String adjustedOrder) {}
