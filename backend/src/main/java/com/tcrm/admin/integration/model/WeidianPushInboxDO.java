package com.tcrm.admin.integration.model;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * One received Weidian push message (ADR-041 §5, design §5.2). Written by the public push endpoint
 * and processed later by task 171; the table has no update actor and no soft delete.
 */
@TableName("crm_weidian_push_inbox")
public class WeidianPushInboxDO {
  @TableId private Long id;
  private Long tenantId;
  private String seq;
  private String source;
  private String msgType;
  private String weidianShopId;
  private String itemId;
  private Integer changeType;
  private String payload;
  private String status;
  private Integer attempts;
  private Instant nextAttemptAt;
  private String resultReason;
  private Long taskId;
  private String errorMessage;
  private Instant receivedAt;
  private Instant processedAt;
  private Instant createTime;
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

  public String getSeq() {
    return seq;
  }

  public void setSeq(String value) {
    seq = value;
  }

  public String getSource() {
    return source;
  }

  public void setSource(String value) {
    source = value;
  }

  public String getMsgType() {
    return msgType;
  }

  public void setMsgType(String value) {
    msgType = value;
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

  public String getPayload() {
    return payload;
  }

  public void setPayload(String value) {
    payload = value;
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

  public String getResultReason() {
    return resultReason;
  }

  public void setResultReason(String value) {
    resultReason = value;
  }

  public Long getTaskId() {
    return taskId;
  }

  public void setTaskId(Long value) {
    taskId = value;
  }

  public String getErrorMessage() {
    return errorMessage;
  }

  public void setErrorMessage(String value) {
    errorMessage = value;
  }

  public Instant getReceivedAt() {
    return receivedAt;
  }

  public void setReceivedAt(Instant value) {
    receivedAt = value;
  }

  public Instant getProcessedAt() {
    return processedAt;
  }

  public void setProcessedAt(Instant value) {
    processedAt = value;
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
