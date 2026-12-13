package com.tcrm.admin.product.model;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.tcrm.admin.shared.BaseEntity;
import java.time.Instant;

/**
 * Sync baseline of one original product (ADR-041 §2/§3, table created by task 175). At most one row
 * per product, created by "refresh from Weidian"; receiving a change push never creates one, so a
 * product without a row does not take part in synchronisation.
 */
@TableName("crm_product_sync_state")
public class ProductSyncStateDO extends BaseEntity {
  /** Owning company. Updates never write this column. */
  @TableField(updateStrategy = FieldStrategy.NEVER)
  private Long tenantId;

  private Long productId;

  /** Synchronised-field revision; one more after every system edit and every refresh. */
  private Long revision;

  private Long sourceSyncedRevision;
  private Long copySyncedRevision;

  /** JSON object text of the last confirmed Weidian values; the conflict baseline. */
  @TableField(typeHandler = JsonbStringTypeHandler.class)
  private String remoteSnapshot;

  @TableField(typeHandler = JsonbStringTypeHandler.class)
  private String detailSnapshot;

  public String getDetailSnapshot() {
    return detailSnapshot;
  }

  public void setDetailSnapshot(String detailSnapshot) {
    this.detailSnapshot = detailSnapshot;
  }

  private String syncStatus;
  private Integer copyTotal;
  private Integer copyFailed;
  private Long lastTaskId;
  private Instant lastSyncedAt;

  /** Clearable: ALWAYS so a successful refresh clears the previous failure. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String lastError;

  public Long getTenantId() {
    return tenantId;
  }

  public void setTenantId(Long value) {
    this.tenantId = value;
  }

  public Long getProductId() {
    return productId;
  }

  public void setProductId(Long value) {
    this.productId = value;
  }

  public Long getRevision() {
    return revision;
  }

  public void setRevision(Long value) {
    this.revision = value;
  }

  public Long getSourceSyncedRevision() {
    return sourceSyncedRevision;
  }

  public void setSourceSyncedRevision(Long value) {
    this.sourceSyncedRevision = value;
  }

  public Long getCopySyncedRevision() {
    return copySyncedRevision;
  }

  public void setCopySyncedRevision(Long value) {
    this.copySyncedRevision = value;
  }

  public String getRemoteSnapshot() {
    return remoteSnapshot;
  }

  public void setRemoteSnapshot(String value) {
    this.remoteSnapshot = value;
  }

  public String getSyncStatus() {
    return syncStatus;
  }

  public void setSyncStatus(String value) {
    this.syncStatus = value;
  }

  public Integer getCopyTotal() {
    return copyTotal;
  }

  public void setCopyTotal(Integer value) {
    this.copyTotal = value;
  }

  public Integer getCopyFailed() {
    return copyFailed;
  }

  public void setCopyFailed(Integer value) {
    this.copyFailed = value;
  }

  public Long getLastTaskId() {
    return lastTaskId;
  }

  public void setLastTaskId(Long value) {
    this.lastTaskId = value;
  }

  public Instant getLastSyncedAt() {
    return lastSyncedAt;
  }

  public void setLastSyncedAt(Instant value) {
    this.lastSyncedAt = value;
  }

  public String getLastError() {
    return lastError;
  }

  public void setLastError(String value) {
    this.lastError = value;
  }
}
