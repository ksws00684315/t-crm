package com.tcrm.admin.order.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tcrm.admin.integration.api.WeidianBusinessApi.RefundDetailResponse;
import com.tcrm.admin.kol.api.KolOwnershipApi;
import com.tcrm.admin.order.api.OrderStatsDateChangedEvent;
import com.tcrm.admin.order.mapper.OrderItemMapper;
import com.tcrm.admin.order.mapper.OrderMapper;
import com.tcrm.admin.order.mapper.OrderSettlementFlowMapper;
import com.tcrm.admin.order.mapper.RefundMapper;
import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import com.tcrm.admin.order.model.RefundDO;
import com.tcrm.admin.order.service.OrderSplitAllocator.Allocation;
import com.tcrm.admin.product.api.KolItemRefDTO;
import com.tcrm.admin.product.api.OrderMappingApi;
import com.tcrm.admin.shared.CurrentTenantResolver;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.shared.TransactionalEvents;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/** Short database transactions only; all external calls finish before entering this service. */
@Service
public class OrderWriter {
  private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

  private final OrderMapper orders;
  private final OrderItemMapper items;
  private final RefundMapper refunds;
  private final OrderAttribution attribution;
  private final OrderCommissionSync commissionSync;
  private final OrderSettlementFlowMapper settlementFlows;
  private final ApplicationEventPublisher events;
  private final CurrentTenantResolver tenantResolver;
  private final OrderFamilyResolver family;
  private final OrderMappingApi mappings;
  private final KolOwnershipApi ownership;

  public OrderWriter(
      OrderMapper orders,
      OrderItemMapper items,
      RefundMapper refunds,
      OrderAttribution attribution,
      OrderCommissionSync commissionSync,
      OrderSettlementFlowMapper settlementFlows,
      ApplicationEventPublisher events,
      CurrentTenantResolver tenantResolver,
      OrderFamilyResolver family,
      OrderMappingApi mappings,
      KolOwnershipApi ownership) {
    this.orders = orders;
    this.items = items;
    this.refunds = refunds;
    this.attribution = attribution;
    this.commissionSync = commissionSync;
    this.settlementFlows = settlementFlows;
    this.events = events;
    this.tenantResolver = tenantResolver;
    this.family = family;
    this.mappings = mappings;
    this.ownership = ownership;
  }

  public OrderDO find(long shopId, String remoteId) {
    return orders.selectOne(
        new LambdaQueryWrapper<OrderDO>()
            .eq(OrderDO::getShopId, shopId)
            .eq(OrderDO::getWeidianOrderId, remoteId));
  }

  public RefundDO findRefund(String weidianRefundNo) {
    return refunds.selectOne(
        new LambdaQueryWrapper<RefundDO>().eq(RefundDO::getWeidianRefundNo, weidianRefundNo));
  }

  @Transactional(rollbackFor = Exception.class)
  public void save(OrderPayloadDTO payload) {
    var next = payload.order();
    var existing =
        orders.selectOne(
            new LambdaQueryWrapper<OrderDO>()
                .eq(OrderDO::getShopId, next.getShopId())
                .eq(OrderDO::getWeidianOrderId, next.getWeidianOrderId())
                .last("FOR UPDATE"));
    if (existing != null
        && OrderFamilyResolver.STATUS_SPLIT.equals(existing.getAttributionStatus())) {
      saveSplitFamily(payload, existing);
      return;
    }
    Integer previousSource = existing == null ? null : existing.getSource();
    if (existing == null) {
      orders.insert(next);
    } else {
      next.setId(existing.getId());
      next.setTenantId(existing.getTenantId());
      next.setSettledTime(existing.getSettledTime());
      orders.updateById(next);
    }
    recordPreIncome(next, existing);
    var previous = listItems(next.getId());
    for (var line : payload.items()) {
      line.setOrderId(next.getId());
      var old =
          previous.stream().filter(i -> i.getSubOrderId().equals(line.getSubOrderId())).findFirst();
      if (old.isPresent()) {
        applyLineUpdate(line, old.get());
        items.updateById(old.get());
      } else {
        items.insert(line);
      }
    }
    // API sync after Excel import: payload is the full line set; drop import-only keys.
    if (Integer.valueOf(2).equals(previousSource) && Integer.valueOf(1).equals(next.getSource())) {
      Set<String> keep = new HashSet<>();
      for (var line : payload.items()) {
        keep.add(line.getSubOrderId());
      }
      for (var old : previous) {
        if (!keep.contains(old.getSubOrderId())) {
          detachRefundsFromItem(old.getId());
          items.deleteById(old.getId());
        }
      }
    }
    var all = listItems(next.getId());
    attribution.apply(next, all, false);
    orders.updateById(next);
    all.forEach(items::updateById);
    // Settlement flows that arrived before their order keep the matched order id current (task 76).
    settlementFlows.backfillOrderId(
        next.getShopId(), next.getWeidianOrderId(), next.getId(), Instant.now());
    commissionSync.sync(next, all);
    markStatsDates(next, existing == null ? null : existing.getPayTime(), next.getPayTime());
  }

  /**
   * Subsequent sync of a split parent (task 187): the payload is the real Weidian order. The parent
   * head is updated but stays the hidden SPLIT anchor; payload lines are distributed over the live
   * children — existing lines keep their child and attribution, new lines follow the automatic
   * mapping into an existing child of the same creator, a new child, or the unmatched child.
   * Vanished lines of an API sync (source 1) are deleted with their refunds moved to the parent;
   * emptied children are logically deleted. Child amounts are re-allocated so their sum equals the
   * parent. Commission runs per child until task 188 moves it to one family-level sync.
   */
  private void saveSplitFamily(OrderPayloadDTO payload, OrderDO parent) {
    var next = payload.order();
    Instant settledTime = parent.getSettledTime();
    String basisReason = parent.getCommissionBasisReason();
    Instant formerParentPayTime = parent.getPayTime();
    next.setId(parent.getId());
    next.setTenantId(parent.getTenantId());
    next.setSettledTime(settledTime);
    // The split parent stays the hidden anchor: SPLIT, no creator, no split columns.
    next.setParentOrderId(null);
    next.setSourceWeidianOrderId(null);
    next.setSplitSeq(null);
    next.setKolId(null);
    next.setBdUserId(null);
    next.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
    orders.updateById(next);

    List<OrderDO> allChildren = new ArrayList<>(family.childrenOf(parent.getId()));
    OrderDO unmatchedChild = null;
    Map<Long, OrderDO> childByKol = new HashMap<>();
    for (OrderDO child : allChildren) {
      if (child.getKolId() != null) {
        childByKol.putIfAbsent(child.getKolId(), child);
      } else if ("UNMATCHED".equals(child.getAttributionStatus())) {
        unmatchedChild = child;
      }
    }
    Map<String, OrderItemDO> existingLines = new HashMap<>();
    for (OrderItemDO line : family.allItems(next)) {
      existingLines.put(line.getSubOrderId(), line);
    }
    int nextSeq = orders.maxSplitSeq(parent.getId());

    for (OrderItemDO line : payload.items()) {
      var old = existingLines.get(line.getSubOrderId());
      if (old != null) {
        applyLineUpdate(line, old);
        items.updateById(old);
        continue;
      }
      // New line: automatic mapping decides the creator child; unmapped lines share the
      // unmatched child (created on demand) and stay attribution_type 0.
      OrderDO target;
      var candidates =
          mappings.findAt(next.getShopId(), line.getWeidianItemId(), next.getPayTime());
      if (candidates.size() == 1) {
        KolItemRefDTO mapping = candidates.getFirst();
        line.setKolId(mapping.kolId());
        line.setProductId(mapping.productId());
        line.setKolItemId(mapping.kolItemId());
        line.setAttributionType(1);
        line.setAttributionTime(Instant.now());
        target = childByKol.get(mapping.kolId());
        if (target == null) {
          target = insertChildCopy(next, parent, mapping.kolId(), "ATTRIBUTED", ++nextSeq);
          allChildren.add(target);
          childByKol.put(mapping.kolId(), target);
        }
      } else {
        if (unmatchedChild == null) {
          unmatchedChild = insertChildCopy(next, parent, null, "UNMATCHED", ++nextSeq);
          allChildren.add(unmatchedChild);
        }
        target = unmatchedChild;
      }
      line.setOrderId(target.getId());
      items.insert(line);
    }

    // An API sync (source 1) is the authoritative full line set: drop vanished lines.
    if (Integer.valueOf(1).equals(next.getSource())) {
      Set<String> keep = new HashSet<>();
      for (OrderItemDO line : payload.items()) {
        keep.add(line.getSubOrderId());
      }
      for (OrderItemDO old : existingLines.values()) {
        if (!keep.contains(old.getSubOrderId())) {
          detachRefundsFromItem(old.getId());
          items.deleteById(old.getId());
        }
      }
    }

    // Delete emptied children; their refunds stay queryable under the parent.
    List<OrderDO> liveChildren = new ArrayList<>();
    for (OrderDO child : allChildren) {
      if (family.itemsOf(child.getId()).isEmpty()) {
        moveRefundsToOrder(child.getId(), parent.getId());
        orders.deleteById(child.getId());
      } else {
        liveChildren.add(child);
      }
    }

    // Re-allocate the parent amounts over the final line set; child heads follow the parent sync.
    List<OrderItemDO> allLines = family.allItems(next);
    Map<Long, Long> kolByItem = new HashMap<>();
    for (OrderItemDO line : allLines) {
      kolByItem.put(line.getId(), line.getKolId());
    }
    Allocation allocation;
    try {
      allocation = OrderSplitAllocator.allocate(next, allLines, kolByItem);
    } catch (OrderSplitAllocator.AllocationException e) {
      throw new IllegalStateException("Split order allocation failed: " + e.getMessage(), e);
    }
    for (OrderDO child : liveChildren) {
      List<OrderItemDO> childLines = family.itemsOf(child.getId());
      Instant formerPayTime = child.getPayTime();
      child.setOrderStatus(next.getOrderStatus());
      child.setRawStatus(next.getRawStatus());
      child.setBuyerHash(next.getBuyerHash());
      child.setOrderTime(next.getOrderTime());
      child.setPayTime(next.getPayTime());
      child.setReceiveTime(next.getReceiveTime());
      child.setCloseTime(next.getCloseTime());
      child.setSettledTime(settledTime);
      child.setCommissionBasisReason(basisReason);
      child.setPayAmount(sumOf(childLines, allocation.linePayAmounts()));
      child.setFreight(sumOf(childLines, allocation.lineFreight()));
      child.setTotalAmount(sumOf(childLines, allocation.lineTotalAmounts()));
      child.setDiscount(sumOf(childLines, allocation.lineDiscounts()));
      child.setSource(next.getSource());
      child.setImportBatchId(next.getImportBatchId());
      child.setLastSyncTime(next.getLastSyncTime());
      child.setSourceUpdateTime(next.getSourceUpdateTime());
      orders.updateById(child);
      markStatsDates(child, formerPayTime, child.getPayTime());
    }
    if (!allLines.isEmpty()) {
      commissionSync.syncFamily(parent.getId());
    }

    recordPreIncome(next, parent);
    // Settlement flows that arrived before their order keep the matched order id current (task 76).
    settlementFlows.backfillOrderId(
        next.getShopId(), next.getWeidianOrderId(), next.getId(), Instant.now());
    markStatsDates(next, formerParentPayTime, next.getPayTime());
  }

  /** Creates a child of a split parent for a newly seen creator or for unmatched lines. */
  private OrderDO insertChildCopy(
      OrderDO next, OrderDO parent, Long kolId, String status, int seq) {
    OrderDO child = new OrderDO();
    child.setShopId(parent.getShopId());
    child.setParentOrderId(parent.getId());
    child.setSourceWeidianOrderId(parent.getWeidianOrderId());
    child.setSplitSeq(seq);
    child.setWeidianOrderId(parent.getWeidianOrderId() + "-" + seq);
    child.setKolId(kolId);
    child.setBdUserId(
        kolId == null || next.getPayTime() == null
            ? null
            : ownership.bdAt(kolId, next.getPayTime()));
    child.setAttributionStatus(status);
    child.setOrderStatus(next.getOrderStatus());
    child.setRawStatus(next.getRawStatus());
    child.setBuyerHash(next.getBuyerHash());
    child.setOrderTime(next.getOrderTime());
    child.setPayTime(next.getPayTime());
    child.setReceiveTime(next.getReceiveTime());
    child.setCloseTime(next.getCloseTime());
    child.setSettledTime(parent.getSettledTime());
    child.setCommissionBasisReason(parent.getCommissionBasisReason());
    // Amounts are re-allocated over the final line set right after distribution.
    child.setPayAmount(ZERO);
    child.setFreight(ZERO);
    child.setTotalAmount(ZERO);
    child.setDiscount(ZERO);
    child.setSource(next.getSource());
    child.setImportBatchId(next.getImportBatchId());
    child.setLastSyncTime(next.getLastSyncTime());
    child.setSourceUpdateTime(next.getSourceUpdateTime());
    child.setTenantId(parent.getTenantId());
    orders.insert(child);
    return child;
  }

  private void moveRefundsToOrder(long fromOrderId, long toOrderId) {
    var moved =
        refunds.selectList(
            new LambdaQueryWrapper<RefundDO>().eq(RefundDO::getOrderId, fromOrderId));
    for (var refund : moved) {
      refund.setOrderId(toOrderId);
      refund.setOrderItemId(null);
      refunds.updateById(refund);
    }
  }

  private static BigDecimal sumOf(List<OrderItemDO> lines, Map<Long, BigDecimal> amounts) {
    BigDecimal sum = ZERO;
    for (OrderItemDO line : lines) {
      sum = sum.add(amounts.getOrDefault(line.getId(), ZERO));
    }
    return sum;
  }

  /** Copies sync fields of an incoming line onto the stored line, keeping stored attribution. */
  private void applyLineUpdate(OrderItemDO line, OrderItemDO row) {
    row.setWeidianItemId(line.getWeidianItemId());
    row.setSkuId(line.getSkuId());
    row.setItemName(line.getItemName());
    row.setSkuName(line.getSkuName());
    row.setQuantity(line.getQuantity());
    row.setPayAmount(line.getPayAmount());
    // A missing incoming price never clears a stored one, so a field-less sync keeps the
    // imported price. When API sync takes over an imported order, a present API price wins.
    if (line.getHistoricalUnitPrice() != null) {
      row.setHistoricalUnitPrice(line.getHistoricalUnitPrice());
    }
  }

  /** The existing order lock serializes the balance comparison with the event append. */
  private void recordPreIncome(OrderDO order, OrderDO previous) {
    boolean eligible =
        order.getPayTime() == null
            && "UNPAID".equals(order.getOrderStatus())
            && !"part_pay".equals(order.getRawStatus());
    if (eligible
        && previous != null
        && (previous.getPayTime() != null || "CLOSED".equals(previous.getOrderStatus()))) {
      return;
    }
    boolean paid = order.getPayTime() != null;
    boolean closed = "CLOSED".equals(order.getOrderStatus());
    if ((!eligible && !paid && !closed) || (eligible && order.getTotalAmount() == null)) {
      return;
    }
    BigDecimal recorded =
        Objects.requireNonNullElse(orders.recordedPreIncome(order.getId()), BigDecimal.ZERO);
    BigDecimal target = eligible ? order.getTotalAmount() : BigDecimal.ZERO;
    BigDecimal difference = target.subtract(recorded);
    if (difference.signum() == 0) {
      return;
    }
    String eventType;
    Instant businessAt;
    if (paid) {
      eventType = "PRE_INCOME_PAID";
      businessAt = order.getPayTime();
    } else if (closed) {
      eventType = "PRE_INCOME_CLOSED";
      businessAt = order.getCloseTime();
    } else if (recorded.signum() == 0) {
      eventType = "PRE_INCOME";
      businessAt = previous == null ? order.getOrderTime() : null;
    } else {
      eventType = "PRE_INCOME_CHANGE";
      businessAt = order.getSourceUpdateTime();
    }
    orders.appendReceivableEvent(order.getId(), eventType, difference, businessAt);
  }

  private void detachRefundsFromItem(Long orderItemId) {
    var linked =
        refunds.selectList(
            new LambdaQueryWrapper<RefundDO>().eq(RefundDO::getOrderItemId, orderItemId));
    for (var refund : linked) {
      refund.setOrderItemId(null);
      refunds.updateById(refund);
    }
  }

  public List<OrderItemDO> listItems(Long orderId) {
    return items.selectList(
        new LambdaQueryWrapper<OrderItemDO>()
            .eq(OrderItemDO::getOrderId, orderId)
            .orderByAsc(OrderItemDO::getId));
  }

  @Transactional(rollbackFor = Exception.class)
  public void saveRefund(long shopId, RefundDetailResponse detail) {
    var root =
        orders.selectOne(
            new LambdaQueryWrapper<OrderDO>()
                .eq(OrderDO::getShopId, shopId)
                .eq(OrderDO::getWeidianOrderId, detail.orderId())
                .last("FOR UPDATE"));
    if (root == null) {
      throw new IllegalStateException("Refund order is missing");
    }
    List<OrderDO> children =
        family.isSplitParent(root) ? family.childrenOf(root.getId()) : List.of();
    var row =
        refunds.selectOne(
            new LambdaQueryWrapper<RefundDO>().eq(RefundDO::getWeidianRefundNo, detail.refundNo()));
    boolean create = row == null;
    Instant formerFinish = create ? null : row.getFinishTime();
    if (create) {
      row = new RefundDO();
    }
    // A split refund routes to the child owning the matched line, otherwise stays on the parent.
    var basic = detail.raw() == null ? null : detail.raw().get("refundBasicInfo");
    List<OrderItemDO> all = children.isEmpty() ? listItems(root.getId()) : family.allItems(root);
    Long itemId = matchRefundItem(all, basic);
    OrderItemDO matched = null;
    if (itemId != null) {
      for (OrderItemDO line : all) {
        if (line.getId().equals(itemId)) {
          matched = line;
          break;
        }
      }
    }
    Long targetOrderId = matched == null ? root.getId() : matched.getOrderId();
    if (!create
        && !Objects.equals(row.getOrderId(), targetOrderId)
        && !isFamilyMember(row.getOrderId(), root, children)) {
      throw new IllegalStateException("Refund identity conflict");
    }
    row.setOrderId(targetOrderId);
    row.setWeidianRefundNo(OrderNormalizer.required(detail.refundNo(), 32));
    row.setAmount(OrderNormalizer.money(detail.refundFeeFen().movePointLeft(2)));
    row.setRefundTime(detail.createdAt());
    row.setFinishTime(detail.finishedAt());
    row.setRawStatus(OrderNormalizer.required(OrderNormalizer.text(basic, "status"), 32));
    // Task 40: normalized dictionaries come from the single mapping place (RefundDictionary).
    row.setRefundStatus(RefundDictionary.statusOf(row.getRawStatus()).name());
    row.setRefundType(
        RefundDictionary.typeOf(
                OrderNormalizer.first(
                    OrderNormalizer.text(basic, "refund_type"),
                    OrderNormalizer.text(basic, "refundType")))
            .name());
    row.setOrderItemId(itemId);
    if (create) {
      refunds.insert(row);
    } else {
      refunds.updateById(row);
    }
    refreshRefundState(root, children, formerFinish, row.getFinishTime());
  }

  /**
   * Item line of a refund: the single {@code orderDescId} line wins, then the unique item+SKU line;
   * null when no line matches uniquely. Over a split family all live child lines take part.
   */
  private Long matchRefundItem(List<OrderItemDO> all, JsonNode basic) {
    Long itemId = null;
    var remoteItems = basic == null ? null : basic.get("itemList");
    if (remoteItems != null && remoteItems.isArray() && remoteItems.size() == 1) {
      var remote = remoteItems.get(0);
      String sub = OrderNormalizer.text(remote, "orderDescId");
      var matches = all.stream().filter(i -> i.getSubOrderId().equals(sub)).toList();
      if (matches.isEmpty()) {
        String remoteItem =
            OrderNormalizer.first(
                OrderNormalizer.text(remote, "curShopItemId"),
                OrderNormalizer.text(remote, "itemId"));
        String remoteSku =
            OrderNormalizer.first(
                OrderNormalizer.text(remote, "curShopSkuId"),
                OrderNormalizer.text(remote, "skuId"));
        matches =
            all.stream()
                .filter(
                    i ->
                        Objects.equals(i.getWeidianItemId(), remoteItem)
                            && (remoteSku == null || Objects.equals(i.getSkuId(), remoteSku)))
                .toList();
      }
      if (matches.size() == 1) {
        itemId = matches.getFirst().getId();
      }
    }
    return itemId;
  }

  private boolean isFamilyMember(Long orderId, OrderDO root, List<OrderDO> children) {
    if (Objects.equals(orderId, root.getId())) {
      return true;
    }
    return children.stream().anyMatch(child -> Objects.equals(child.getId(), orderId));
  }

  private void markStatsDates(OrderDO order, Instant former, Instant next) {
    Long tenantId = TenantScope.companyId();
    if (tenantId == null) {
      tenantId = tenantResolver.currentLoginTenantId();
    }
    if (tenantId == null) {
      tenantId = order.getTenantId();
    }
    TransactionalEvents.publish(
        events,
        new OrderStatsDateChangedEvent(
            tenantId, order.getId(), Objects.equals(former, next) ? null : former));
  }

  /**
   * Inserts one completed refund from Excel import ({@code raw_status = 10}). Resolves {@code
   * order_item_id} when {@code subOrderId} uniquely matches a line — over a split family, all live
   * child lines take part and the refund then sits on the owning child; otherwise it stays on the
   * root order with a null link.
   *
   * @return {@code false} when the order is missing in this shop
   */
  @Transactional(rollbackFor = Exception.class)
  public boolean saveImportedRefund(
      long shopId, String weidianOrderId, String subOrderId, RefundDO row) {
    var locked =
        orders.selectOne(
            new LambdaQueryWrapper<OrderDO>()
                .eq(OrderDO::getShopId, shopId)
                .eq(OrderDO::getWeidianOrderId, weidianOrderId)
                .last("FOR UPDATE"));
    if (locked == null) {
      return false;
    }
    List<OrderDO> children =
        family.isSplitParent(locked) ? family.childrenOf(locked.getId()) : List.of();
    List<OrderItemDO> all =
        children.isEmpty() ? listItems(locked.getId()) : family.allItems(locked);
    Long itemId = null;
    if (subOrderId != null && !subOrderId.isBlank()) {
      var matches = all.stream().filter(i -> i.getSubOrderId().equals(subOrderId)).toList();
      if (matches.size() == 1) {
        itemId = matches.getFirst().getId();
      }
    }
    OrderItemDO matched = null;
    if (itemId != null) {
      for (OrderItemDO line : all) {
        if (line.getId().equals(itemId)) {
          matched = line;
          break;
        }
      }
    }
    row.setOrderId(matched == null ? locked.getId() : matched.getOrderId());
    row.setOrderItemId(itemId);
    row.setRawStatus("10");
    // Imported refunds are completed ones by template; their type is not in the template.
    row.setRefundStatus(RefundDictionary.statusOf("10").name());
    row.setRefundType(RefundDictionary.typeOf(null).name());
    refunds.insert(row);
    refreshRefundState(locked, children, null, null);
    return true;
  }

  /**
   * Recomputes per-line refund totals and runs commission for the whole order family (task 187):
   * for an unsplit order only the root, for a split parent root plus every live child. Each order
   * also gets a statistics-date event so refund-driven views refresh.
   */
  private void refreshRefundState(
      OrderDO root, List<OrderDO> children, Instant formerFinish, Instant finishTime) {
    List<OrderDO> familyOrders = new ArrayList<>();
    familyOrders.add(root);
    familyOrders.addAll(children);
    for (OrderDO order : familyOrders) {
      var orderItems = listItems(order.getId());
      // Only SUCCESS refunds count (task 40 §3.1); same rows as the previous raw_status = '10'.
      var completed =
          refunds.selectList(
              new LambdaQueryWrapper<RefundDO>()
                  .eq(RefundDO::getOrderId, order.getId())
                  .eq(RefundDO::getRefundStatus, "SUCCESS"));
      for (var item : orderItems) {
        item.setRefundAmount(
            completed.stream()
                .filter(f -> Objects.equals(f.getOrderItemId(), item.getId()))
                .map(RefundDO::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        items.updateById(item);
      }
      order.setLastSyncTime(Instant.now());
      orders.updateById(order);
      markStatsDates(order, formerFinish, finishTime);
    }
    if (children.isEmpty()) {
      commissionSync.sync(root, listItems(root.getId()));
    } else {
      commissionSync.syncFamily(root.getId());
    }
  }
}
