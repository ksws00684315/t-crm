package com.tcrm.admin.product.model;

/** Valid copy count of one original product, from a grouped query over crm_kol_item. */
public class ProductCopyTotal {
  private Long productId;
  private Integer total;

  public Long getProductId() {
    return productId;
  }

  public void setProductId(Long value) {
    productId = value;
  }

  public Integer getTotal() {
    return total;
  }

  public void setTotal(Integer value) {
    total = value;
  }
}
