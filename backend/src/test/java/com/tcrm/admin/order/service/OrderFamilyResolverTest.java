package com.tcrm.admin.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tcrm.admin.order.mapper.OrderItemMapper;
import com.tcrm.admin.order.mapper.OrderMapper;
import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import java.util.List;
import org.junit.jupiter.api.Test;

class OrderFamilyResolverTest {
  private final OrderMapper orders = mock(OrderMapper.class);
  private final OrderItemMapper items = mock(OrderItemMapper.class);
  private final OrderFamilyResolver resolver = new OrderFamilyResolver(orders, items);

  @Test
  void shouldResolveParentChildAndDisplayOrderNumber() {
    OrderDO root = new OrderDO();
    root.setId(10L);
    root.setWeidianOrderId("WD-1");
    root.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
    OrderDO child = new OrderDO();
    child.setId(20L);
    child.setParentOrderId(10L);
    child.setWeidianOrderId("WD-1-1");
    child.setSourceWeidianOrderId("WD-1");
    when(orders.selectById(10L)).thenReturn(root);
    when(orders.selectById(20L)).thenReturn(child);

    assertThat(resolver.rootOf(root)).isSameAs(root);
    assertThat(resolver.rootOf(child)).isSameAs(root);
    assertThat(resolver.isSplitParent(root)).isTrue();
    assertThat(resolver.isChild(child)).isTrue();
    assertThat(resolver.isChild(root)).isFalse();
    assertThat(resolver.displayOrderNo(child)).isEqualTo("WD-1");
    assertThat(resolver.displayOrderNo(root)).isEqualTo("WD-1");
    assertThat(resolver.displayOrderNo(null)).isNull();
  }

  @Test
  void shouldFindRootChildrenAndCollectItems() {
    OrderDO root = new OrderDO();
    root.setId(10L);
    root.setShopId(5L);
    root.setWeidianOrderId("WD-1");
    OrderDO child = new OrderDO();
    child.setId(20L);
    child.setParentOrderId(10L);
    OrderItemDO rootLine = new OrderItemDO();
    rootLine.setId(2L);
    OrderItemDO childLine = new OrderItemDO();
    childLine.setId(1L);
    when(orders.selectOne(any())).thenReturn(root);
    when(orders.selectList(any())).thenReturn(List.of(child));
    when(items.selectList(any()))
        .thenReturn(List.of(rootLine), List.of(rootLine), List.of(childLine));

    assertThat(resolver.findRoot(5L, "WD-1")).isSameAs(root);
    assertThat(resolver.childrenOf(10L)).containsExactly(child);
    assertThat(resolver.itemsOf(10L)).containsExactly(rootLine);
    assertThat(resolver.allItems(root)).extracting(OrderItemDO::getId).containsExactly(1L, 2L);
  }
}
