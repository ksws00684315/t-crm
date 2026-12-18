package com.tcrm.admin.order.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Split preview and result of one order family (task 186). {@code orderNo} is always the real
 * Weidian order number; children are identified by {@code id} and {@code splitSeq}.
 */
public record OrderSplitDTO(
    Long parentOrderId,
    String orderNo,
    Long shopId,
    String attributionStatus,
    Instant payTime,
    BigDecimal payAmount,
    List<Line> lines,
    List<Child> children) {

  /** One item line with its current owner/child and auto candidate creator. */
  public record Line(
      Long id,
      String itemName,
      String skuName,
      String weidianItemId,
      Integer quantity,
      BigDecimal payAmount,
      BigDecimal refundAmount,
      Long currentOrderId,
      Integer splitSeq,
      Long kolId,
      String kolCode,
      String kolName,
      Integer attributionType,
      String manualReason) {}

  /** One existing child order of a split parent. */
  public record Child(
      Long id,
      String orderNo,
      Integer splitSeq,
      String attributionStatus,
      Long kolId,
      String kolCode,
      String kolName,
      BigDecimal payAmount,
      BigDecimal freight,
      BigDecimal totalAmount,
      BigDecimal discount) {}
}
