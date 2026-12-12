package com.tcrm.admin.product.controller;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * Conflict decision (ADR-041 §6): {@code SYSTEM} keeps the system values, {@code WEIDIAN}
 * refreshes.
 */
public record SyncConflictResolutionRequest(
    @NotBlank @Pattern(regexp = "SYSTEM|WEIDIAN") String decision) {}
