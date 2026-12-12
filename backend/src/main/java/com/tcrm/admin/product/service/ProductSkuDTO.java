package com.tcrm.admin.product.service;

import java.util.List;

/**
 * One SKU of an original product as returned by the product detail (§6.2). {@code price} is a
 * 2-decimal string.
 */
public record ProductSkuDTO(
    Long id,
    List<AttrValue> attrValues,
    String price,
    Integer stock,
    String imageUrl,
    String merchantCode) {

  /** One specification attribute of the SKU combination, in Weidian's order. */
  public record AttrValue(String attrTitle, String attrValue) {}
}
