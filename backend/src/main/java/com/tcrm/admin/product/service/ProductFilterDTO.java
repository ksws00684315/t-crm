package com.tcrm.admin.product.service;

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
    int size) {}
