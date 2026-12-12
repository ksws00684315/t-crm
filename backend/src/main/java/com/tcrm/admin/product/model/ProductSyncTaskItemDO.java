package com.tcrm.admin.product.model;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * One target of a source-product sync round (ADR-041 §3, table created by task 175): the Weidian
 * source item or one valid copy. No logical deletion. {@code update_time} doubles as the worker's
 * claim lease, the same rule as {@code crm_kol_cleanup_item}.
 */
@TableName("crm_product_sync_task_item")
public class ProductSyncTaskItemDO {
  @TableId private Long id;

  /** Owning company. Updates never write this column. */
  @TableField(updateStrategy = FieldStrategy.NEVER)
  private Long tenantId;

  private Long taskId;
  private Long productId;

  /** {@code SOURCE} (the Weidian source item) or {@code COPY} (a valid copy). */
  private String targetType;

  private Long kolItemId;
  private Long kolId;
  private Long shopId;
  private String weidianItemId;
  private String status;
  private Integer attempts;
  private Instant nextAttemptAt;
  private Long pushedRevision;

  /** Current Weidian values stored when the source item hits a conflict. */
  @TableField(typeHandler = JsonbStringTypeHandler.class)
  private String remoteSnapshot;

  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String errorMessage;

  /** Success with something worth investigating, for example unmatched SKUs on a copy. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String remark;

  private Instant startedAt;
  private Instant finishedAt;

  @TableField(fill = FieldFill.INSERT)
  private Instant createTime;

  /** Also the worker's claim lease. */
  @TableField(fill = FieldFill.INSERT_UPDATE)
  private Instant updateTime;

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

  public Long getTaskId() {
    return taskId;
  }

  public void setTaskId(Long value) {
    taskId = value;
  }

  public Long getProductId() {
    return productId;
  }

  public void setProductId(Long value) {
    productId = value;
  }

  public String getTargetType() {
    return targetType;
  }

  public void setTargetType(String value) {
    targetType = value;
  }

  public Long getKolItemId() {
    return kolItemId;
  }

  public void setKolItemId(Long value) {
    kolItemId = value;
  }

  public Long getKolId() {
    return kolId;
  }

  public void setKolId(Long value) {
    kolId = value;
  }

  public Long getShopId() {
    return shopId;
  }

  public void setShopId(Long value) {
    shopId = value;
  }

  public String getWeidianItemId() {
    return weidianItemId;
  }

  public void setWeidianItemId(String value) {
    weidianItemId = value;
  }

  public String getStatus() {
    return status;
  }

  public void setStatus(String value) {
    status = value;
  }

  public Integer getAttempts() {
    return attempts;
  }

  public void setAttempts(Integer value) {
    attempts = value;
  }

  public Instant getNextAttemptAt() {
    return nextAttemptAt;
  }

  public void setNextAttemptAt(Instant value) {
    nextAttemptAt = value;
  }

  public Long getPushedRevision() {
    return pushedRevision;
  }

  public void setPushedRevision(Long value) {
    pushedRevision = value;
  }

  public String getRemoteSnapshot() {
    return remoteSnapshot;
  }

  public void setRemoteSnapshot(String value) {
    remoteSnapshot = value;
  }

  public String getErrorMessage() {
    return errorMessage;
  }

  public void setErrorMessage(String value) {
    errorMessage = value;
  }

  public String getRemark() {
    return remark;
  }

  public void setRemark(String value) {
    remark = value;
  }

  public Instant getStartedAt() {
    return startedAt;
  }

  public void setStartedAt(Instant value) {
    startedAt = value;
  }

  public Instant getFinishedAt() {
    return finishedAt;
  }

  public void setFinishedAt(Instant value) {
    finishedAt = value;
  }

  public Instant getCreateTime() {
    return createTime;
  }

  public void setCreateTime(Instant value) {
    createTime = value;
  }

  public Instant getUpdateTime() {
    return updateTime;
  }

  public void setUpdateTime(Instant value) {
    updateTime = value;
  }
}
