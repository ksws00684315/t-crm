package com.tcrm.admin.product.controller;

import com.tcrm.admin.shared.PageResult;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;

/** Task-detail page query (design §6.2): {@code status} is one of the five detail states. */
public record SyncTaskItemQuery(
    @Pattern(regexp = "\\s*(pending|processing|success|failed|skipped)?\\s*") String status,
    @Min(1) @Max(PageResult.MAX_PAGE) Integer page,
    @Min(1) @Max(100) Integer size,
    @Pattern(regexp = "SOURCE|COPY") String targetType,
    @Pattern(regexp = "[0-9]{1,32}") String itemId) {
  public int pageOrDefault() {
    return page == null ? 1 : page;
  }

  public int sizeOrDefault() {
    return size == null ? 20 : size;
  }

  public String statusFilter() {
    return status == null || status.isBlank() ? null : status.strip();
  }
}
