package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.ProductRules;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record AddSourceProductRequest(
    @NotNull @Min(1) Long shopId,
    @NotNull @Pattern(regexp = ProductRules.WEIDIAN_ID_PATTERN) String itemId) {}
