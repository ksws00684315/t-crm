package com.tcrm.admin.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import com.tcrm.admin.order.service.OrderSplitAllocator.Allocation;
import com.tcrm.admin.order.service.OrderSplitAllocator.AllocationException;
import com.tcrm.admin.order.service.OrderSplitAllocator.Group;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OrderSplitAllocatorTest {
  @Test
  void shouldAllocateOrderAmountsAcrossKolAndNonKolGroups() {
    OrderDO parent = order("100.00", "10.00", "110.00", "10.00");
    List<OrderItemDO> lines = List.of(line(1L, "60.00"), line(2L, "40.00"));
    Map<Long, Long> target = new LinkedHashMap<>();
    target.put(1L, 100L);
    target.put(2L, null);

    Allocation allocation = OrderSplitAllocator.allocate(parent, lines, target);

    assertThat(allocation.linePayAmounts().get(1L)).isEqualByComparingTo("60.00");
    assertThat(allocation.linePayAmounts().get(2L)).isEqualByComparingTo("40.00");
    assertThat(allocation.groups().get(Group.kol(100L)).payAmount()).isEqualByComparingTo("60.00");
    assertThat(allocation.groups().get(Group.kol(100L)).freight()).isEqualByComparingTo("6.00");
    assertThat(allocation.groups().get(Group.nonKolGroup()).payAmount())
        .isEqualByComparingTo("40.00");
    assertThat(allocation.groups().get(Group.kol(100L)).totalAmount())
        .isEqualByComparingTo("66.00");
    assertThat(allocation.groups().get(Group.nonKolGroup()).freight()).isEqualByComparingTo("4.00");
  }

  @Test
  void shouldAssignRoundingTailToLargestPayAndKeepGroupTotalsExact() {
    OrderDO parent = order("100.00", "0.00", "100.00", "0.00");
    List<OrderItemDO> lines = List.of(line(3L, "1.00"), line(1L, "1.00"), line(2L, "1.00"));
    Map<Long, Long> target = new LinkedHashMap<>();
    target.put(3L, 200L);
    target.put(1L, 100L);
    target.put(2L, 200L);

    Allocation allocation = OrderSplitAllocator.allocate(parent, lines, target);

    // 33.33 + 33.33 + 33.34: the 0.01 tail goes to the smallest line id among equal largest pays.
    assertThat(allocation.linePayAmounts().get(1L)).isEqualByComparingTo("33.34");
    assertThat(allocation.linePayAmounts().get(3L)).isEqualByComparingTo("33.33");
    assertThat(allocation.linePayAmounts().get(2L)).isEqualByComparingTo("33.33");
    assertThat(allocation.groups().get(Group.kol(100L)).payAmount()).isEqualByComparingTo("33.34");
    assertThat(allocation.groups().get(Group.kol(200L)).payAmount()).isEqualByComparingTo("66.66");
  }

  @Test
  void shouldFailWhenNonZeroPayCannotBeAllocatedOverZeroLines() {
    OrderDO parent = order("10.00", "0.00", "10.00", "0.00");
    List<OrderItemDO> lines = List.of(line(1L, "0.00"), line(2L, "0.00"));
    Map<Long, Long> target = new LinkedHashMap<>();
    target.put(1L, 100L);
    target.put(2L, 200L);

    assertThatThrownBy(() -> OrderSplitAllocator.allocate(parent, lines, target))
        .isInstanceOf(AllocationException.class);
  }

  @Test
  void shouldAllowZeroPayOnAllZeroLines() {
    OrderDO parent = order("0.00", "0.00", "0.00", "0.00");
    List<OrderItemDO> lines = List.of(line(1L, "0.00"), line(2L, "0.00"));
    Map<Long, Long> target = new LinkedHashMap<>();
    target.put(1L, 100L);
    target.put(2L, 200L);

    Allocation allocation = OrderSplitAllocator.allocate(parent, lines, target);

    assertThat(allocation.groups().get(Group.kol(100L)).payAmount()).isEqualByComparingTo("0.00");
    assertThat(allocation.groups().get(Group.kol(200L)).payAmount()).isEqualByComparingTo("0.00");
  }

  @Test
  void shouldRejectMissingTargetLine() {
    OrderDO parent = order("10.00", "0.00", "10.00", "0.00");
    List<OrderItemDO> lines = List.of(line(1L, "10.00"));
    Map<Long, Long> target = new LinkedHashMap<>();
    target.put(2L, 100L);

    assertThatThrownBy(() -> OrderSplitAllocator.allocate(parent, lines, target))
        .isInstanceOf(AllocationException.class);
  }

  @Test
  void shouldTreatNullOptionalAmountsAsZero() {
    OrderDO parent = new OrderDO();
    parent.setPayAmount(new BigDecimal("10.00"));
    List<OrderItemDO> lines = List.of(line(1L, "10.00"));
    Map<Long, Long> target = new LinkedHashMap<>();
    target.put(1L, 100L);

    Allocation allocation = OrderSplitAllocator.allocate(parent, lines, target);

    assertThat(allocation.groups().get(Group.kol(100L)).freight()).isEqualByComparingTo("0.00");
    assertThat(allocation.groups().get(Group.kol(100L)).totalAmount()).isEqualByComparingTo("0.00");
    assertThat(allocation.groups().get(Group.kol(100L)).discount()).isEqualByComparingTo("0.00");
  }

  @Test
  void shouldFailWhenParentPayAmountIsNull() {
    OrderDO parent = new OrderDO();
    List<OrderItemDO> lines = List.of(line(1L, "10.00"));
    Map<Long, Long> target = new LinkedHashMap<>();
    target.put(1L, 100L);

    assertThatThrownBy(() -> OrderSplitAllocator.allocate(parent, lines, target))
        .isInstanceOf(AllocationException.class);
  }

  private static OrderDO order(
      String payAmount, String freight, String totalAmount, String discount) {
    OrderDO order = new OrderDO();
    order.setPayAmount(new BigDecimal(payAmount));
    order.setFreight(new BigDecimal(freight));
    order.setTotalAmount(new BigDecimal(totalAmount));
    order.setDiscount(new BigDecimal(discount));
    return order;
  }

  private static OrderItemDO line(long id, String payAmount) {
    OrderItemDO item = new OrderItemDO();
    item.setId(id);
    item.setPayAmount(new BigDecimal(payAmount));
    return item;
  }
}
