package com.tcrm.admin.product.controller;

/** Published product image bytes returned by the public image endpoint (design §6.2). */
public record ProductImageVO(String contentType, byte[] content) {}
