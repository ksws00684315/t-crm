package com.tcrm.admin.product.controller;

import com.tcrm.admin.shared.PageResult;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** Page query of a product's sync task history (design §6.2). */
public record SyncTaskPageQuery(
    @Min(1) @Max(PageResult.MAX_PAGE) Integer page, @Min(1) @Max(100) Integer size) {
  public int pageOrDefault() {
    return page == null ? 1 : page;
  }

  public int sizeOrDefault() {
    return size == null ? 20 : size;
  }
}
