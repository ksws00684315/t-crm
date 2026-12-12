package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.ProductFilterDTO;
import com.tcrm.admin.product.service.ProductRules;
import com.tcrm.admin.shared.PageResult;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * List query. {@code syncStatus} is one of the seven interface values; {@code NOT_TRACKED} means
 * the product has no sync state row (ADR-041 §3).
 */
public record ProductQuery(
    @Size(max = 64) String keyword,
    @Min(1) Long shopId,
    @Min(0) @Max(1) Integer status,
    @Size(max = ProductRules.MAX_CATEGORY) String category,
    @Pattern(
            regexp = "\\s*(NOT_TRACKED|SYNCED|PENDING|SYNCING|PARTIAL_FAILED|FAILED|CONFLICT)?\\s*")
        String syncStatus,
    @Min(1) @Max(PageResult.MAX_PAGE) Integer page,
    @Min(1) @Max(100) Integer size) {
  ProductFilterDTO toFilter() {
    return new ProductFilterDTO(
        keyword,
        shopId,
        status,
        category,
        syncStatus == null || syncStatus.isBlank() ? null : syncStatus.strip(),
        page == null ? 1 : page,
        size == null ? 20 : size);
  }
}
