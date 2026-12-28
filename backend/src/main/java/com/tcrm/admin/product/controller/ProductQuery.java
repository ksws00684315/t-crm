package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.ProductFilterDTO;
import com.tcrm.admin.product.service.ProductRules;
import com.tcrm.admin.shared.PageResult;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;

/**
 * List query. {@code syncStatus} is one of the seven interface values; {@code NOT_TRACKED} means
 * the product has no sync state row (ADR-041 §3).
 */
public record ProductQuery(
    @Size(max = 64) String keyword,
    @Size(max = 200) String name,
    @Size(max = 32) String itemId,
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate createdFrom,
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate createdTo,
    @DecimalMin("0") @Digits(integer = 12, fraction = 2) BigDecimal minPrice,
    @DecimalMin("0") @Digits(integer = 12, fraction = 2) BigDecimal maxPrice,
    @Min(0) Long minSales,
    @Min(0) Long maxSales,
    @Min(1) Long shopId,
    @Min(0) @Max(1) Integer status,
    @Size(max = ProductRules.MAX_CATEGORY) String category,
    @Pattern(
            regexp = "\\s*(NOT_TRACKED|SYNCED|PENDING|SYNCING|PARTIAL_FAILED|FAILED|CONFLICT)?\\s*")
        String syncStatus,
    @Min(1) @Max(PageResult.MAX_PAGE) Integer page,
    @Pattern(regexp = "^(asc|desc)?$") String adjustedOrder,
    @Min(1) @Max(100) Integer size) {
  ProductFilterDTO toFilter() {
    return new ProductFilterDTO(
        keyword,
        shopId,
        status,
        category,
        syncStatus == null || syncStatus.isBlank() ? null : syncStatus.strip(),
        page == null ? 1 : page,
        size == null ? 20 : size,
        name,
        itemId,
        createdFrom,
        createdTo,
        minPrice,
        maxPrice,
        minSales,
        maxSales,
        adjustedOrder == null || adjustedOrder.isBlank() ? null : adjustedOrder);
  }

  @AssertTrue
  public boolean isRangeValid() {
    return ordered(createdFrom, createdTo)
        && ordered(minPrice, maxPrice)
        && ordered(minSales, maxSales);
  }

  private static <T extends Comparable<? super T>> boolean ordered(T from, T to) {
    return from == null || to == null || from.compareTo(to) <= 0;
  }
}
