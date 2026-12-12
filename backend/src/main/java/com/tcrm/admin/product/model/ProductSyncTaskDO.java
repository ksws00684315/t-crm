package com.tcrm.admin.product.model;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * One source-product sync round (ADR-041 §3, table created by task 175). The table has no logical
 * deletion and no {@code update_by}: it is a process record written by the system, kept 180 days. A
 * partial unique index keeps at most one unfinished task per product.
 */
@TableName("crm_product_sync_task")
public class ProductSyncTaskDO {
  @TableId private Long id;

  /** Owning company. Updates never write this column. */
  @TableField(updateStrategy = FieldStrategy.NEVER)
  private Long tenantId;

  private Long productId;
  private String triggerType;
  private Long basedOnRevision;
  private Boolean includeSource;
  private String status;
  private Integer totalCount;
  private Integer successCount;
  private Integer failCount;
  private Integer skipCount;

  /** Who triggered the task; null for a system-triggered task. */
  @TableField(fill = FieldFill.INSERT)
  private Long createBy;

  @TableField(fill = FieldFill.INSERT)
  private Instant createTime;

  /** Also the worker's claim lease. */
  @TableField(fill = FieldFill.INSERT_UPDATE)
  private Instant updateTime;

  private Instant startedAt;
  private Instant finishedAt;

  /** Clearable: ALWAYS so a retried task can drop the previous reason. */
  @TableField(updateStrategy = FieldStrategy.ALWAYS)
  private String errorMessage;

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

  public Long getProductId() {
    return productId;
  }

  public void setProductId(Long value) {
    productId = value;
  }

  public String getTriggerType() {
    return triggerType;
  }

  public void setTriggerType(String value) {
    triggerType = value;
  }

  public Long getBasedOnRevision() {
    return basedOnRevision;
  }

  public void setBasedOnRevision(Long value) {
    basedOnRevision = value;
  }

  public Boolean getIncludeSource() {
    return includeSource;
  }

  public void setIncludeSource(Boolean value) {
    includeSource = value;
  }

  public String getStatus() {
    return status;
  }

  public void setStatus(String value) {
    status = value;
  }

  public Integer getTotalCount() {
    return totalCount;
  }

  public void setTotalCount(Integer value) {
    totalCount = value;
  }

  public Integer getSuccessCount() {
    return successCount;
  }

  public void setSuccessCount(Integer value) {
    successCount = value;
  }

  public Integer getFailCount() {
    return failCount;
  }

  public void setFailCount(Integer value) {
    failCount = value;
  }

  public Integer getSkipCount() {
    return skipCount;
  }

  public void setSkipCount(Integer value) {
    skipCount = value;
  }

  public Long getCreateBy() {
    return createBy;
  }

  public void setCreateBy(Long value) {
    createBy = value;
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

  public String getErrorMessage() {
    return errorMessage;
  }

  public void setErrorMessage(String value) {
    errorMessage = value;
  }
}
