package com.tcrm.admin.order.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tcrm.admin.order.mapper.OrderItemMapper;
import com.tcrm.admin.order.mapper.OrderMapper;
import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Read-only resolver for the split-order family (task 186). A real Weidian order is one parent row;
 * after a manual split, its items live on child orders whose {@code parentOrderId} points to the
 * parent and whose {@code sourceWeidianOrderId} holds the real order number.
 */
@Component
public class OrderFamilyResolver {
  /** Attribution status of a parent order that has been split into child orders. */
  public static final String STATUS_SPLIT = "SPLIT";

  private final OrderMapper orders;
  private final OrderItemMapper items;

  public OrderFamilyResolver(OrderMapper orders, OrderItemMapper items) {
    this.orders = orders;
    this.items = items;
  }

  /**
   * Unsplit or split parent by shop + real Weidian order number; null when no such order exists.
   */
  public OrderDO findRoot(long shopId, String weidianOrderId) {
    return orders.selectOne(
        new LambdaQueryWrapper<OrderDO>()
            .eq(OrderDO::getShopId, shopId)
            .eq(OrderDO::getWeidianOrderId, weidianOrderId)
            .isNull(OrderDO::getParentOrderId));
  }

  /** Root order for a normal, split-parent or child order id. */
  public OrderDO rootOf(OrderDO order) {
    return order.getParentOrderId() == null ? order : orders.selectById(order.getParentOrderId());
  }

  /** Whether this row is a parent that has already been split into child orders. */
  public boolean isSplitParent(OrderDO order) {
    return order != null && STATUS_SPLIT.equals(order.getAttributionStatus());
  }

  /** Whether this row is a child created by a split. */
  public boolean isChild(OrderDO order) {
    return order != null && order.getParentOrderId() != null;
  }

  /** Live children of a split parent ordered by split sequence. */
  public List<OrderDO> childrenOf(long parentId) {
    return orders.selectList(
        new LambdaQueryWrapper<OrderDO>()
            .eq(OrderDO::getParentOrderId, parentId)
            .orderByAsc(OrderDO::getSplitSeq)
            .orderByAsc(OrderDO::getId));
  }

  /** Items of a single order ordered by id. */
  public List<OrderItemDO> itemsOf(long orderId) {
    return items.selectList(
        new LambdaQueryWrapper<OrderItemDO>()
            .eq(OrderItemDO::getOrderId, orderId)
            .orderByAsc(OrderItemDO::getId));
  }

  /**
   * Every live item of an order family: the root's own items plus all children's items (a split
   * parent normally has none of its own).
   */
  public List<OrderItemDO> allItems(OrderDO root) {
    List<OrderItemDO> result = new ArrayList<>(itemsOf(root.getId()));
    for (OrderDO child : childrenOf(root.getId())) {
      result.addAll(itemsOf(child.getId()));
    }
    result.sort((a, b) -> Long.compare(a.getId(), b.getId()));
    return result;
  }

  /** Real Weidian order number for display: child uses its source number. */
  public String displayOrderNo(OrderDO order) {
    if (order == null) {
      return null;
    }
    return order.getSourceWeidianOrderId() == null
        ? order.getWeidianOrderId()
        : order.getSourceWeidianOrderId();
  }
}
