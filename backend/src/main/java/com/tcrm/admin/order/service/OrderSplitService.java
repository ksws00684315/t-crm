package com.tcrm.admin.order.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tcrm.admin.kol.api.KolApi;
import com.tcrm.admin.kol.api.KolOwnershipApi;
import com.tcrm.admin.kol.api.KolRefDTO;
import com.tcrm.admin.order.api.OrderStatsDateChangedEvent;
import com.tcrm.admin.order.mapper.OrderItemMapper;
import com.tcrm.admin.order.mapper.OrderMapper;
import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import com.tcrm.admin.order.service.OrderSplitAllocator.Allocation;
import com.tcrm.admin.order.service.OrderSplitAllocator.AllocationException;
import com.tcrm.admin.order.service.OrderSplitAllocator.Group;
import com.tcrm.admin.order.service.OrderSplitAllocator.GroupAmounts;
import com.tcrm.admin.security.api.AccountDTO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.TransactionalEvents;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Splits an abnormal multi-creator order into one single-creator child order per target group and
 * reconciles an existing split on re-submission (task 186). One group is stored directly on the
 * parent without children; two or more groups create child orders with allocated amounts.
 */
@Service
public class OrderSplitService {
  private static final String STATUS_ATTRIBUTED = "ATTRIBUTED";
  private static final String STATUS_NON_KOL = "NON_KOL";
  private static final String STATUS_CONFLICT = "CONFLICT";
  private static final String STATUS_UNMATCHED = "UNMATCHED";

  private final OrderMapper orders;
  private final OrderItemMapper items;
  private final OrderFamilyResolver family;
  private final OrderAttribution attribution;
  private final OrderCommissionSync commissionSync;
  private final KolApi kols;
  private final KolOwnershipApi ownership;
  private final CurrentUserContext current;
  private final ApplicationEventPublisher events;

  public OrderSplitService(
      OrderMapper orders,
      OrderItemMapper items,
      OrderFamilyResolver family,
      OrderAttribution attribution,
      OrderCommissionSync commissionSync,
      KolApi kols,
      KolOwnershipApi ownership,
      CurrentUserContext current,
      ApplicationEventPublisher events) {
    this.orders = orders;
    this.items = items;
    this.family = family;
    this.attribution = attribution;
    this.commissionSync = commissionSync;
    this.kols = kols;
    this.ownership = ownership;
    this.current = current;
    this.events = events;
  }

  /** Read-only split preview/result of one order family; accepts parent or child order id. */
  @Transactional(readOnly = true)
  public OrderSplitDTO preview(Long orderId) {
    OrderDO row = orders.selectById(orderId);
    if (row == null) {
      throw new BusinessException(ErrorCode.COMMON_NOT_FOUND);
    }
    OrderDO root = row.getParentOrderId() == null ? row : orders.selectById(row.getParentOrderId());
    if (root == null) {
      throw new BusinessException(ErrorCode.COMMON_NOT_FOUND);
    }
    requireAccess(root);
    return buildPreview(root);
  }

  /** Initial split of an abnormal parent order. */
  @Transactional(rollbackFor = Exception.class)
  public OrderSplitDTO split(Long parentId, List<OrderSplitTarget> targets, String reason) {
    reason = normalizeReason(reason);
    OrderDO parent = lockParent(parentId);
    requireAccess(parent);
    if (parent.getParentOrderId() != null || family.isSplitParent(parent)) {
      throw new BusinessException(ErrorCode.ORDER_SPLIT_STATE_CONFLICT);
    }
    if (parent.getPayTime() == null) {
      throw new BusinessException(ErrorCode.COMMON_CONFLICT);
    }
    if (!List.of(STATUS_CONFLICT, STATUS_UNMATCHED).contains(parent.getAttributionStatus())) {
      throw new BusinessException(ErrorCode.ORDER_SPLIT_STATE_CONFLICT);
    }
    List<OrderItemDO> lines = family.itemsOf(parent.getId());
    Map<Long, OrderSplitTarget> targetByItem = validateTargets(lines, targets);
    List<OrderDO> existingChildren = List.of();
    apply(parent, lines, targetByItem, reason, existingChildren);
    return buildPreview(parent);
  }

  /**
   * Re-splits an already split parent: moves lines, creates/removes children, recalculates amounts.
   */
  @Transactional(rollbackFor = Exception.class)
  public OrderSplitDTO resplit(Long parentId, List<OrderSplitTarget> targets, String reason) {
    reason = normalizeReason(reason);
    OrderDO parent = lockParent(parentId);
    requireAccess(parent);
    if (parent.getParentOrderId() != null || !family.isSplitParent(parent)) {
      throw new BusinessException(ErrorCode.ORDER_SPLIT_STATE_CONFLICT);
    }
    if (parent.getPayTime() == null) {
      throw new BusinessException(ErrorCode.COMMON_CONFLICT);
    }
    List<OrderDO> existingChildren = lockChildren(parent.getId());
    List<OrderItemDO> lines = family.allItems(parent);
    Map<Long, OrderSplitTarget> targetByItem = validateTargets(lines, targets);
    apply(parent, lines, targetByItem, reason, existingChildren);
    return buildPreview(parent);
  }

  private void apply(
      OrderDO parent,
      List<OrderItemDO> lines,
      Map<Long, OrderSplitTarget> targetByItem,
      String reason,
      List<OrderDO> existingChildren) {
    Map<Group, List<OrderItemDO>> groups = groupLines(lines, targetByItem);
    if (groups.size() == 1) {
      applySingleGroup(parent, lines, targetByItem, reason, existingChildren);
      return;
    }
    Allocation allocation;
    try {
      Map<Long, Long> kolByItem = new HashMap<>();
      targetByItem.forEach(
          (itemId, target) -> kolByItem.put(itemId, target.nonKol() ? null : target.kolId()));
      allocation = OrderSplitAllocator.allocate(parent, lines, kolByItem);
    } catch (AllocationException e) {
      throw new BusinessException(ErrorCode.ORDER_SPLIT_ALLOCATION_FAILED);
    }

    Map<Group, OrderDO> existingByGroup = new LinkedHashMap<>();
    for (OrderDO child : existingChildren) {
      Group group = groupOfChild(child);
      if (group != null) {
        existingByGroup.putIfAbsent(group, child);
      }
    }
    Map<Group, OrderDO> childByGroup = new LinkedHashMap<>();
    Set<Long> usedChildIds = new HashSet<>();
    int nextSeq = orders.maxSplitSeq(parent.getId());
    Instant now = Instant.now();
    for (Group group : groups.keySet()) {
      GroupAmounts amounts = allocation.groups().get(group);
      OrderDO child = existingByGroup.get(group);
      if (child == null) {
        nextSeq++;
        child = newChild(parent, group, amounts, nextSeq, now);
        orders.insert(child);
      } else {
        updateChild(child, parent, group, amounts, now);
        usedChildIds.add(child.getId());
      }
      childByGroup.put(group, child);
    }
    if (existingChildren.isEmpty()) {
      // Parent becomes a hidden split anchor; its lines move to children below.
      parent.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
      parent.setKolId(null);
      parent.setBdUserId(null);
      orders.updateById(parent);
    }

    for (OrderItemDO line : lines) {
      OrderSplitTarget target = targetByItem.get(line.getId());
      Group group = target.nonKol() ? Group.nonKolGroup() : Group.kol(target.kolId());
      OrderDO child = childByGroup.get(group);
      applyItemTarget(parent, line, child, target, reason, now);
      items.updateById(line);
    }

    // Remove children whose group disappeared; their lines were moved above.
    for (OrderDO oldChild : existingChildren) {
      if (usedChildIds.contains(oldChild.getId())) {
        continue;
      }
      Long remaining =
          items.selectCount(
              new LambdaQueryWrapper<OrderItemDO>().eq(OrderItemDO::getOrderId, oldChild.getId()));
      if (remaining != null && remaining == 0) {
        orders.deleteById(oldChild.getId());
      }
    }

    syncAndMarkDates(parent, childByGroup.values());
  }

  private void applySingleGroup(
      OrderDO parent,
      List<OrderItemDO> lines,
      Map<Long, OrderSplitTarget> targetByItem,
      String reason,
      List<OrderDO> existingChildren) {
    OrderSplitTarget first = targetByItem.get(lines.getFirst().getId());
    Long kolId = first.nonKol() ? null : first.kolId();
    Instant now = Instant.now();
    // Collapse any existing children back onto the parent.
    for (OrderItemDO line : lines) {
      OrderSplitTarget target = targetByItem.get(line.getId());
      if (existingChildren.isEmpty()) {
        line.setKolItemId(attribution.manualKolItemId(parent, line, kolId));
        line.setKolId(kolId);
        line.setAttributionType(kolId == null ? 3 : 2);
        line.setManualReason(reason);
        line.setAttributionTime(now);
      } else {
        applyItemTarget(parent, line, parent, target, reason, now);
      }
      line.setOrderId(parent.getId());
      items.updateById(line);
    }
    parent.setKolId(kolId);
    parent.setAttributionStatus(kolId == null ? STATUS_NON_KOL : STATUS_ATTRIBUTED);
    parent.setBdUserId(
        kolId == null || parent.getPayTime() == null
            ? null
            : ownership.bdAt(kolId, parent.getPayTime()));
    orders.updateById(parent);
    for (OrderDO child : existingChildren) {
      Long remaining =
          items.selectCount(
              new LambdaQueryWrapper<OrderItemDO>().eq(OrderItemDO::getOrderId, child.getId()));
      if (remaining != null && remaining == 0) {
        orders.deleteById(child.getId());
      }
    }
    commissionSync.sync(parent, lines);
    publishDate(parent.getId(), parent);
  }

  /** One family commission sync (task 188) plus the stats-date events of every affected order. */
  private void syncAndMarkDates(OrderDO parent, java.util.Collection<OrderDO> children) {
    commissionSync.syncFamily(parent.getId());
    for (OrderDO child : children) {
      publishDate(child.getId(), parent);
    }
    publishDate(parent.getId(), parent);
  }

  private void publishDate(long orderId, OrderDO order) {
    TransactionalEvents.publish(
        events, new OrderStatsDateChangedEvent(tenantId(order), orderId, null));
  }

  private long tenantId(OrderDO order) {
    if (order != null && order.getTenantId() != null) {
      return order.getTenantId();
    }
    AccountDTO user = current.user();
    if (user.tenantId() != null) {
      return user.tenantId();
    }
    return 0L;
  }

  private void applyItemTarget(
      OrderDO parent,
      OrderItemDO item,
      OrderDO targetChild,
      OrderSplitTarget target,
      String reason,
      Instant now) {
    Long oldOrderId = item.getOrderId();
    if (target.nonKol()) {
      item.setKolId(null);
      item.setKolItemId(null);
      item.setAttributionType(3);
      item.setManualReason(reason);
      item.setAttributionTime(now);
    } else {
      Long targetKol = target.kolId();
      boolean alreadyThisKol = Objects.equals(item.getKolId(), targetKol);
      boolean inChild = oldOrderId != null && !oldOrderId.equals(parent.getId());
      Integer type = item.getAttributionType();
      boolean auto = alreadyThisKol && (type == null || type == 1 || type == 4);
      boolean keepManual = alreadyThisKol && type != null && type == 2 && inChild;
      if (auto) {
        item.setAttributionType(1);
        if (!inChild) {
          item.setManualReason(null);
        }
        if (item.getAttributionTime() == null) {
          item.setAttributionTime(now);
        }
      } else if (keepManual) {
        item.setAttributionType(2);
      } else {
        item.setKolId(targetKol);
        item.setKolItemId(attribution.manualKolItemId(parent, item, targetKol));
        item.setAttributionType(2);
        item.setManualReason(reason);
        item.setAttributionTime(now);
      }
    }
    item.setOrderId(targetChild.getId());
  }

  private OrderDO newChild(
      OrderDO parent, Group group, GroupAmounts amounts, int seq, Instant now) {
    OrderDO child = new OrderDO();
    child.setShopId(parent.getShopId());
    child.setParentOrderId(parent.getId());
    child.setSourceWeidianOrderId(parent.getWeidianOrderId());
    child.setSplitSeq(seq);
    child.setWeidianOrderId(syntheticOrderNo(parent, seq));
    child.setKolId(group.nonKol() ? null : group.kolId());
    child.setBdUserId(
        group.nonKol() || parent.getPayTime() == null
            ? null
            : ownership.bdAt(group.kolId(), parent.getPayTime()));
    child.setAttributionStatus(group.nonKol() ? STATUS_NON_KOL : STATUS_ATTRIBUTED);
    child.setOrderStatus(parent.getOrderStatus());
    child.setRawStatus(parent.getRawStatus());
    child.setBuyerHash(parent.getBuyerHash());
    child.setOrderTime(parent.getOrderTime());
    child.setPayTime(parent.getPayTime());
    child.setReceiveTime(parent.getReceiveTime());
    child.setCloseTime(parent.getCloseTime());
    child.setSettledTime(parent.getSettledTime());
    child.setCommissionBasisReason(parent.getCommissionBasisReason());
    child.setPayAmount(amounts.payAmount());
    child.setFreight(amounts.freight());
    child.setTotalAmount(amounts.totalAmount());
    child.setDiscount(amounts.discount());
    child.setSource(parent.getSource());
    child.setImportBatchId(parent.getImportBatchId());
    child.setLastSyncTime(parent.getLastSyncTime());
    child.setSourceUpdateTime(parent.getSourceUpdateTime());
    child.setTenantId(parent.getTenantId());
    return child;
  }

  private void updateChild(
      OrderDO child, OrderDO parent, Group group, GroupAmounts amounts, Instant now) {
    child.setKolId(group.nonKol() ? null : group.kolId());
    child.setBdUserId(
        group.nonKol() || parent.getPayTime() == null
            ? null
            : ownership.bdAt(group.kolId(), parent.getPayTime()));
    child.setAttributionStatus(group.nonKol() ? STATUS_NON_KOL : STATUS_ATTRIBUTED);
    child.setOrderStatus(parent.getOrderStatus());
    child.setRawStatus(parent.getRawStatus());
    child.setBuyerHash(parent.getBuyerHash());
    child.setOrderTime(parent.getOrderTime());
    child.setPayTime(parent.getPayTime());
    child.setReceiveTime(parent.getReceiveTime());
    child.setCloseTime(parent.getCloseTime());
    child.setSettledTime(parent.getSettledTime());
    child.setCommissionBasisReason(parent.getCommissionBasisReason());
    child.setPayAmount(amounts.payAmount());
    child.setFreight(amounts.freight());
    child.setTotalAmount(amounts.totalAmount());
    child.setDiscount(amounts.discount());
    child.setSource(parent.getSource());
    child.setImportBatchId(parent.getImportBatchId());
    child.setLastSyncTime(parent.getLastSyncTime());
    child.setSourceUpdateTime(parent.getSourceUpdateTime());
    orders.updateById(child);
  }

  private static String syntheticOrderNo(OrderDO parent, int seq) {
    return parent.getWeidianOrderId() + "-" + seq;
  }

  private static Group groupOfChild(OrderDO child) {
    if (!List.of(STATUS_ATTRIBUTED, STATUS_NON_KOL).contains(child.getAttributionStatus())) {
      return null;
    }
    if (STATUS_NON_KOL.equals(child.getAttributionStatus()) || child.getKolId() == null) {
      return Group.nonKolGroup();
    }
    return Group.kol(child.getKolId());
  }

  private Map<Group, List<OrderItemDO>> groupLines(
      List<OrderItemDO> lines, Map<Long, OrderSplitTarget> targetByItem) {
    Map<Group, List<OrderItemDO>> groups = new LinkedHashMap<>();
    Set<Long> kolIds = new HashSet<>();
    boolean nonKol = false;
    for (OrderSplitTarget target : targetByItem.values()) {
      if (target.nonKol()) {
        nonKol = true;
      } else {
        kolIds.add(target.kolId());
      }
    }
    List<Long> sortedKolIds = kolIds.stream().sorted().toList();
    for (Long kolId : sortedKolIds) {
      groups.put(Group.kol(kolId), new ArrayList<>());
    }
    if (nonKol) {
      groups.put(Group.nonKolGroup(), new ArrayList<>());
    }
    for (OrderItemDO line : lines) {
      OrderSplitTarget target = targetByItem.get(line.getId());
      Group group = target.nonKol() ? Group.nonKolGroup() : Group.kol(target.kolId());
      groups.get(group).add(line);
    }
    return groups;
  }

  private static String normalizeReason(String reason) {
    if (reason == null || reason.isBlank()) {
      return null;
    }
    String trimmed = reason.trim();
    if (trimmed.length() > 255) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED);
    }
    return trimmed;
  }

  private Map<Long, OrderSplitTarget> validateTargets(
      List<OrderItemDO> lines, List<OrderSplitTarget> targets) {
    if (targets == null || targets.isEmpty() || lines.isEmpty()) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED);
    }
    Map<Long, OrderSplitTarget> byItem = new HashMap<>();
    for (OrderSplitTarget target : targets) {
      if (target == null
          || target.orderItemId() == null
          || (target.kolId() != null) == target.nonKol()) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED);
      }
      if (byItem.put(target.orderItemId(), target) != null) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED);
      }
    }
    Set<Long> lineIds = lines.stream().map(OrderItemDO::getId).collect(Collectors.toSet());
    if (byItem.size() != lineIds.size() || !byItem.keySet().containsAll(lineIds)) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED);
    }
    Set<Long> kolIds = new HashSet<>();
    for (OrderSplitTarget target : byItem.values()) {
      if (!target.nonKol()) {
        kolIds.add(target.kolId());
      }
    }
    if (!kolIds.isEmpty()) {
      Set<Long> found =
          kols.listByIds(kolIds).stream().map(KolRefDTO::id).collect(Collectors.toSet());
      if (!found.containsAll(kolIds)) {
        throw new BusinessException(ErrorCode.COMMON_NOT_FOUND);
      }
    }
    return byItem;
  }

  private OrderSplitDTO buildPreview(OrderDO root) {
    List<OrderDO> children = family.childrenOf(root.getId());
    Map<Long, Integer> seqByOrder = new HashMap<>();
    for (OrderDO child : children) {
      if (child.getSplitSeq() != null) {
        seqByOrder.put(child.getId(), child.getSplitSeq());
      }
    }
    List<OrderItemDO> lines = family.allItems(root);
    Set<Long> kolIds = new HashSet<>();
    for (OrderItemDO line : lines) {
      if (line.getKolId() != null) {
        kolIds.add(line.getKolId());
      }
    }
    for (OrderDO child : children) {
      if (child.getKolId() != null) {
        kolIds.add(child.getKolId());
      }
    }
    Map<Long, KolRefDTO> kolById =
        kols.listByIds(kolIds).stream()
            .collect(Collectors.toMap(KolRefDTO::id, ref -> ref, (a, b) -> a));
    List<OrderSplitDTO.Line> lineDtos =
        lines.stream()
            .map(
                line -> {
                  KolRefDTO kol = line.getKolId() == null ? null : kolById.get(line.getKolId());
                  return new OrderSplitDTO.Line(
                      line.getId(),
                      line.getItemName(),
                      line.getSkuName(),
                      line.getWeidianItemId(),
                      line.getQuantity(),
                      line.getPayAmount(),
                      line.getRefundAmount(),
                      line.getOrderId(),
                      seqByOrder.get(line.getOrderId()),
                      line.getKolId(),
                      kol == null ? null : kol.kolCode(),
                      kol == null ? null : kol.name(),
                      line.getAttributionType(),
                      line.getManualReason());
                })
            .toList();
    List<OrderSplitDTO.Child> childDtos =
        children.stream()
            .map(
                child -> {
                  KolRefDTO kol = child.getKolId() == null ? null : kolById.get(child.getKolId());
                  return new OrderSplitDTO.Child(
                      child.getId(),
                      family.displayOrderNo(child),
                      child.getSplitSeq(),
                      child.getAttributionStatus(),
                      child.getKolId(),
                      kol == null ? null : kol.kolCode(),
                      kol == null ? null : kol.name(),
                      child.getPayAmount(),
                      child.getFreight(),
                      child.getTotalAmount(),
                      child.getDiscount());
                })
            .toList();
    return new OrderSplitDTO(
        root.getId(),
        family.displayOrderNo(root),
        root.getShopId(),
        root.getAttributionStatus(),
        root.getPayTime(),
        root.getPayAmount(),
        lineDtos,
        childDtos);
  }

  private OrderDO lockParent(Long id) {
    OrderDO row =
        orders.selectOne(
            new LambdaQueryWrapper<OrderDO>().eq(OrderDO::getId, id).last("FOR UPDATE"));
    if (row == null) {
      throw new BusinessException(ErrorCode.COMMON_NOT_FOUND);
    }
    if (row.getParentOrderId() != null) {
      throw new BusinessException(ErrorCode.ORDER_SPLIT_STATE_CONFLICT);
    }
    return row;
  }

  private List<OrderDO> lockChildren(long parentId) {
    return orders.selectList(
        new LambdaQueryWrapper<OrderDO>()
            .eq(OrderDO::getParentOrderId, parentId)
            .orderByAsc(OrderDO::getId)
            .last("FOR UPDATE"));
  }

  private void requireAccess(OrderDO root) {
    AccountDTO user = current.user();
    if (user.ownScope() && !Objects.equals(root.getBdUserId(), user.id())) {
      throw new BusinessException(ErrorCode.AUTH_FORBIDDEN);
    }
  }
}
