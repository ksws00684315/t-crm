package com.tcrm.admin.order.controller;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Confirmation body of deleting a creator archive; {@code kolCode} matches {@code
 * crm_kol.kol_code}.
 */
public record DeleteCreatorRequest(@NotBlank @Size(max = 16) String kolCode) {}
