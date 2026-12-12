package com.tcrm.admin.product.service;

import java.math.BigDecimal;
import java.util.List;

/**
 * One operator edit (ADR-041 §4 step 2). {@code images} is the complete ordered image list and its
 * first element becomes {@code image_url}; {@code stock} belongs to a product without SKUs; {@code
 * skus} is required for a product with SKUs and carries every model's new price and stock (task
 * 170). The item-level {@code price} of a product with SKUs is derived from the models.
 */
public record EditProductCommand(
    String name,
    String category,
    String imageUrl,
    List<String> images,
    BigDecimal price,
    BigDecimal rate,
    Integer stock,
    List<EditSku> skus,
    Long expectedRevision) {

  /** One existing model of a product with SKUs; {@code id} must be one of its current rows. */
  public record EditSku(Long id, BigDecimal price, Integer stock) {}
}
