package com.tcrm.admin.product.model;

/** A live child binding with its own creator and shop. */
public record ProductChildRow(
    String itemId, String creatorName, String creatorCode, String shopName, String shopCode) {}
