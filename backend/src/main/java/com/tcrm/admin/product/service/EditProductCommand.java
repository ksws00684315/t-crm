package com.tcrm.admin.product.service;

import java.math.BigDecimal;
import java.util.List;

/**
 * One operator edit (ADR-041 §4 step 2). {@code images} is the complete ordered image list and its
 * first element becomes {@code image_url}; {@code stock} belongs to a product without SKUs; {@code
 * skus} is the complete target model set for a product with SKUs (task 180). {@code id} updates an
 * existing model, {@code attrValues} adds one, and omitted ids delete models. The item-level {@code
 * price} of a product with SKUs is derived from the models.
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

  /** One target model of a product with SKUs: exactly one of {@code id} or {@code attrValues}. */
  public record EditSku(
      Long id,
      List<EditAttribute> attrValues,
      BigDecimal price,
      Integer stock,
      String merchantCode) {
    public EditSku(Long id, List<EditAttribute> attrValues, BigDecimal price, Integer stock) {
      this(id, attrValues, price, stock, null);
    }
  }

  /** One attribute name and value of a new model. */
  public record EditAttribute(String attrTitle, String attrValue) {}
}
