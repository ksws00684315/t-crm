package com.tcrm.admin.product.controller;

import com.tcrm.admin.product.service.ProductRules;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record EditProductPresentationRequest(
    @NotBlank @Size(max = 100) String name,
    @Size(max = ProductRules.MAX_IMAGE_URL) @Pattern(regexp = "^$|https://[^\\s/?#]+\\S*")
        String imageUrl,
    Boolean titleOnly) {}
