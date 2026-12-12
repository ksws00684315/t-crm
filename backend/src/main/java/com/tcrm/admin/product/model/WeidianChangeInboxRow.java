package com.tcrm.admin.product.model;

/**
 * Trigger fields of one inbox row, read by the product module when handling a Weidian change (task
 * 171). Only what locating the source product needs: the row id and company arrive through the
 * port, the message body is never used.
 */
public class WeidianChangeInboxRow {
  private Long id;
  private Long tenantId;
  private String weidianShopId;
  private String itemId;
  private Integer changeType;

  public Long getId() {
    return id;
  }

  public void setId(Long value) {
    id = value;
  }

  public Long getTenantId() {
    return tenantId;
  }

  public void setTenantId(Long value) {
    tenantId = value;
  }

  public String getWeidianShopId() {
    return weidianShopId;
  }

  public void setWeidianShopId(String value) {
    weidianShopId = value;
  }

  public String getItemId() {
    return itemId;
  }

  public void setItemId(String value) {
    itemId = value;
  }

  public Integer getChangeType() {
    return changeType;
  }

  public void setChangeType(Integer value) {
    changeType = value;
  }
}
