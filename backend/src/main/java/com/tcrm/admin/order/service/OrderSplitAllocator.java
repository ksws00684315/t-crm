package com.tcrm.admin.order.service;

import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure money allocation for splitting one abnormal parent order into one child order per creator
 * group (task 186). Line-level pay amounts follow the same pay-ratio allocation as the commission
 * basis; freight, total and discount use the same ratio and tail rule. Group sums always equal the
 * parent's value.
 */
public final class OrderSplitAllocator {
  public static final String GROUP_NON_KOL = "NON_KOL";

  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

  private OrderSplitAllocator() {}

  /** Allocation group: one creator or the non-creator group. */
  public record Group(Long kolId, boolean nonKol) {
    public static Group kol(long kolId) {
      return new Group(kolId, false);
    }

    public static Group nonKolGroup() {
      return new Group(null, true);
    }
  }

  /** Allocated amounts of one group. */
  public record GroupAmounts(
      Group group,
      List<Long> itemIds,
      BigDecimal payAmount,
      BigDecimal freight,
      BigDecimal totalAmount,
      BigDecimal discount) {}

  /** Per-line allocations and group totals. */
  public record Allocation(
      Map<Long, BigDecimal> linePayAmounts,
      Map<Long, BigDecimal> lineFreight,
      Map<Long, BigDecimal> lineTotalAmounts,
      Map<Long, BigDecimal> lineDiscounts,
      Map<Group, GroupAmounts> groups) {}

  /** Thrown when a non-zero parent amount cannot be allocated over all-zero item pay amounts. */
  public static final class AllocationException extends RuntimeException {
    public AllocationException(String message) {
      super(message);
    }
  }

  /**
   * Allocates the parent's order-level amounts over the given items and pills them into groups.
   *
   * @param kolByItemId target group per line id; {@code null} value means the non-creator group
   */
  public static Allocation allocate(
      OrderDO parent, List<OrderItemDO> items, Map<Long, Long> kolByItemId) {
    if (items == null || items.isEmpty()) {
      throw new AllocationException("No order items to allocate");
    }
    for (OrderItemDO item : items) {
      if (!kolByItemId.containsKey(item.getId())) {
        throw new AllocationException("Missing split target for item " + item.getId());
      }
    }
    Map<Long, BigDecimal> pay = allocateRequired("payAmount", parent.getPayAmount(), items);
    Map<Long, BigDecimal> freight = allocateOptional("freight", parent.getFreight(), items);
    Map<Long, BigDecimal> total = allocateOptional("totalAmount", parent.getTotalAmount(), items);
    Map<Long, BigDecimal> discount = allocateOptional("discount", parent.getDiscount(), items);

    Map<Group, GroupAmounts> groups = new LinkedHashMap<>();
    for (OrderItemDO item : items) {
      Long kolId = kolByItemId.get(item.getId());
      Group group = kolId == null ? Group.nonKolGroup() : Group.kol(kolId);
      GroupAmounts current = groups.get(group);
      List<Long> ids = current == null ? new ArrayList<>() : new ArrayList<>(current.itemIds());
      ids.add(item.getId());
      groups.put(
          group,
          new GroupAmounts(
              group,
              List.copyOf(ids),
              add(current == null ? null : current.payAmount(), pay.get(item.getId())),
              add(current == null ? null : current.freight(), freight.get(item.getId())),
              add(current == null ? null : current.totalAmount(), total.get(item.getId())),
              add(current == null ? null : current.discount(), discount.get(item.getId()))));
    }

    assertSum("payAmount", parent.getPayAmount(), groups.values(), GroupAmounts::payAmount);
    assertSum("freight", parent.getFreight(), groups.values(), GroupAmounts::freight);
    assertSum("totalAmount", parent.getTotalAmount(), groups.values(), GroupAmounts::totalAmount);
    assertSum("discount", parent.getDiscount(), groups.values(), GroupAmounts::discount);
    return new Allocation(
        Map.copyOf(pay), Map.copyOf(freight), Map.copyOf(total), Map.copyOf(discount), groups);
  }

  private static Map<Long, BigDecimal> allocateRequired(
      String field, BigDecimal total, List<OrderItemDO> items) {
    if (total == null) {
      throw new AllocationException("Parent " + field + " is null");
    }
    Map<Long, BigDecimal> allocated = SettlementBasisCalculator.allocate(total, items);
    if (allocated == null) {
      throw new AllocationException("Cannot allocate " + field + " over zero item pay amounts");
    }
    return allocated;
  }

  private static Map<Long, BigDecimal> allocateOptional(
      String field, BigDecimal total, List<OrderItemDO> items) {
    if (total == null) {
      Map<Long, BigDecimal> zeros = new LinkedHashMap<>();
      for (OrderItemDO item : items) {
        zeros.put(item.getId(), ZERO);
      }
      return zeros;
    }
    Map<Long, BigDecimal> allocated = SettlementBasisCalculator.allocate(total, items);
    if (allocated == null) {
      throw new AllocationException("Cannot allocate " + field + " over zero item pay amounts");
    }
    return allocated;
  }

  private static BigDecimal add(BigDecimal current, BigDecimal value) {
    return (current == null ? ZERO : current).add(value == null ? ZERO : value);
  }

  private static void assertSum(
      String field,
      BigDecimal parentValue,
      java.util.Collection<GroupAmounts> groups,
      java.util.function.Function<GroupAmounts, BigDecimal> getter) {
    if (parentValue == null) {
      return;
    }
    BigDecimal sum = ZERO;
    for (GroupAmounts group : groups) {
      sum = sum.add(getter.apply(group));
    }
    if (sum.compareTo(parentValue) != 0) {
      throw new AllocationException(
          "Group sums of " + field + " do not equal parent: " + sum + " vs " + parentValue);
    }
  }
}
