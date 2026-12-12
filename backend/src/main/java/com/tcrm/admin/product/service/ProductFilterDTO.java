package com.tcrm.admin.product.service;

import java.math.BigDecimal;
import java.time.LocalDate;

public record ProductFilterDTO(
    String keyword,
    Long shopId,
    Integer status,
    String category,
    int page,
    int size,
    String name,
    String itemId,
    LocalDate createdFrom,
    LocalDate createdTo,
    BigDecimal minPrice,
    BigDecimal maxPrice,
    Long minSales,
    Long maxSales) {}
