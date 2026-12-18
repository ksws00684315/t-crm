package com.tcrm.admin.order.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tcrm.admin.order.api.OrderItemInfoApi;
import com.tcrm.admin.order.mapper.OrderItemMapper;
import com.tcrm.admin.order.mapper.OrderMapper;
import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Order item display info for other modules (task 63). Company isolation is the tenant plugin's
 * job; the caller runs inside the company scope of the business record it is writing.
 */
@Service
public class OrderItemInfoService implements OrderItemInfoApi {
  private final OrderItemMapper items;
  private final OrderMapper orders;

  public OrderItemInfoService(OrderItemMapper items, OrderMapper orders) {
    this.items = items;
    this.orders = orders;
  }

  @Override
  @Transactional(readOnly = true)
  public List<OrderItemInfoDTO> listByIds(Collection<Long> ids) {
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    List<OrderItemDO> rows =
        items.selectList(new LambdaQueryWrapper<OrderItemDO>().in(OrderItemDO::getId, ids));
    if (rows.isEmpty()) {
      return List.of();
    }
    List<Long> orderIds = rows.stream().map(OrderItemDO::getOrderId).distinct().toList();
    Map<Long, String> orderNoById = new HashMap<>();
    for (OrderDO order : orders.selectBatchIds(orderIds)) {
      orderNoById.put(
          order.getId(),
          order.getSourceWeidianOrderId() == null
              ? order.getWeidianOrderId()
              : order.getSourceWeidianOrderId());
    }
    return rows.stream()
        .map(
            row ->
                new OrderItemInfoDTO(
                    row.getId(),
                    row.getOrderId(),
                    orderNoById.get(row.getOrderId()),
                    row.getWeidianItemId(),
                    row.getSkuId(),
                    row.getItemName(),
                    row.getSkuName(),
                    row.getProductId(),
                    row.getKolId()))
        .toList();
  }

  @Override
  @Transactional(readOnly = true)
  public List<OrderAmountDTO> listOrderAmounts(Collection<Long> orderIds) {
    if (orderIds == null || orderIds.isEmpty()) {
      return List.of();
    }
    Map<Long, BigDecimal> freightById = new HashMap<>();
    for (OrderDO order : orders.selectBatchIds(orderIds)) {
      freightById.put(
          order.getId(), order.getFreight() == null ? BigDecimal.ZERO : order.getFreight());
    }
    if (freightById.isEmpty()) {
      return List.of();
    }
    // 商品总价 shares the order detail's exact formula (task 107 basis; extracted in the task 115
    // review so both call sites can never drift).
    Map<Long, List<OrderItemDO>> linesByOrder =
        items
            .selectList(
                new LambdaQueryWrapper<OrderItemDO>()
                    .select(
                        OrderItemDO::getId,
                        OrderItemDO::getOrderId,
                        OrderItemDO::getHistoricalUnitPrice,
                        OrderItemDO::getQuantity)
                    .in(OrderItemDO::getOrderId, freightById.keySet()))
            .stream()
            .collect(Collectors.groupingBy(OrderItemDO::getOrderId));
    List<OrderAmountDTO> result = new ArrayList<>();
    for (var entry : freightById.entrySet()) {
      List<OrderItemDO> lines = linesByOrder.getOrDefault(entry.getKey(), List.of());
      result.add(
          new OrderAmountDTO(entry.getKey(), OrderService.goodsTotalOf(lines), entry.getValue()));
    }
    return result;
  }
}
