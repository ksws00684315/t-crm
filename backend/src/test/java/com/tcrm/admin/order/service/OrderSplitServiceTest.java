package com.tcrm.admin.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tcrm.admin.kol.api.KolApi;
import com.tcrm.admin.kol.api.KolOwnershipApi;
import com.tcrm.admin.kol.api.KolRefDTO;
import com.tcrm.admin.order.api.OrderStatsDateChangedEvent;
import com.tcrm.admin.order.mapper.OrderItemMapper;
import com.tcrm.admin.order.mapper.OrderMapper;
import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import com.tcrm.admin.security.api.AccountDTO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.TestTransactions;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

class OrderSplitServiceTest {
  private static final Instant PAID = Instant.parse("2026-12-01T08:00:00Z");

  private final OrderMapper orders = mock(OrderMapper.class);
  private final OrderItemMapper items = mock(OrderItemMapper.class);
  private final OrderFamilyResolver family = mock(OrderFamilyResolver.class);
  private final OrderAttribution attribution = mock(OrderAttribution.class);
  private final OrderCommissionSync commissionSync = mock(OrderCommissionSync.class);
  private final KolApi kols = mock(KolApi.class);
  private final KolOwnershipApi ownership = mock(KolOwnershipApi.class);
  private final CurrentUserContext current = mock(CurrentUserContext.class);
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final OrderSplitService service =
      new OrderSplitService(
          orders, items, family, attribution, commissionSync, kols, ownership, current, events);

  @BeforeEach
  void setUp() {
    AccountDTO user = mock(AccountDTO.class);
    when(user.ownScope()).thenReturn(false);
    when(user.tenantId()).thenReturn(1L);
    when(current.user()).thenReturn(user);
  }

  @Test
  void shouldRejectUnpaidOrder() {
    OrderDO parent = parent();
    parent.setPayTime(null);
    when(orders.selectOne(any())).thenReturn(parent);

    assertThatThrownBy(() -> service.split(10L, List.of(target(20L, 100L)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_CONFLICT);
  }

  @Test
  void shouldRejectAlreadySplitOrAttributedParent() {
    OrderDO attributed = parent();
    attributed.setAttributionStatus("ATTRIBUTED");
    when(orders.selectOne(any())).thenReturn(attributed);

    assertThatThrownBy(() -> service.split(10L, List.of(target(20L, 100L)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.ORDER_SPLIT_STATE_CONFLICT);
  }

  @Test
  void shouldRequireEveryLineToHaveExactlyOneTarget() {
    OrderDO parent = parent();
    when(orders.selectOne(any())).thenReturn(parent);
    when(family.itemsOf(10L)).thenReturn(List.of(line(20L), line(21L)));

    assertThatThrownBy(() -> service.split(10L, List.of(target(20L, 100L)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_VALIDATION_FAILED);
  }

  @Test
  void shouldRejectUnknownCreator() {
    OrderDO parent = parent();
    when(orders.selectOne(any())).thenReturn(parent);
    when(family.itemsOf(10L)).thenReturn(List.of(line(20L)));
    when(kols.listByIds(any())).thenReturn(List.of());

    assertThatThrownBy(() -> service.split(10L, List.of(target(20L, 100L)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_NOT_FOUND);
  }

  @Test
  void shouldRejectDuplicateOrInvalidTargets() {
    OrderDO parent = parent();
    when(orders.selectOne(any())).thenReturn(parent);
    when(family.itemsOf(10L)).thenReturn(List.of(line(20L)));

    assertThatThrownBy(
            () -> service.split(10L, List.of(target(20L, 100L), target(20L, 100L)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_VALIDATION_FAILED);
    assertThatThrownBy(
            () -> service.split(10L, List.of(new OrderSplitTarget(20L, null, false)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_VALIDATION_FAILED);
    assertThatThrownBy(
            () -> service.split(10L, List.of(new OrderSplitTarget(20L, 100L, true)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_VALIDATION_FAILED);
    assertThatThrownBy(() -> service.split(10L, List.of(target(20L, 100L)), " "))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_VALIDATION_FAILED);
  }

  @Test
  void shouldAcceptKnownCreatorAndNonKolTargets() {
    OrderDO parent = parent();
    when(orders.selectOne(any())).thenReturn(parent);
    when(family.itemsOf(10L)).thenReturn(List.of(line(20L), line(21L)));
    when(kols.listByIds(any()))
        .thenReturn(List.of(new KolRefDTO(100L, "K100", "Creator", true, null)));

    // Validation passes into allocation; the unpaid/zero-line path is not reached here.
    assertThatThrownBy(
            () ->
                service.split(
                    10L,
                    List.of(target(20L, 100L), new OrderSplitTarget(21L, null, true)),
                    "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.ORDER_SPLIT_ALLOCATION_FAILED);
  }

  @Test
  void shouldPreviewFamilyLinesAndChildren() {
    OrderDO parent = parent();
    OrderDO child = child(20L, 1, 100L, "ATTRIBUTED");
    OrderItemDO item = line(30L);
    item.setOrderId(20L);
    item.setKolId(100L);
    item.setPayAmount(new BigDecimal("10.00"));
    when(orders.selectById(20L)).thenReturn(child);
    when(orders.selectById(10L)).thenReturn(parent);
    when(family.childrenOf(10L)).thenReturn(List.of(child));
    when(family.allItems(parent)).thenReturn(List.of(item));
    when(family.displayOrderNo(parent)).thenReturn("WD-1");
    when(family.displayOrderNo(child)).thenReturn("WD-1");
    when(kols.listByIds(any()))
        .thenReturn(List.of(new KolRefDTO(100L, "K100", "Creator", true, 77L)));

    OrderSplitDTO byChild = service.preview(20L);
    assertThat(byChild.parentOrderId()).isEqualTo(10L);
    assertThat(byChild.orderNo()).isEqualTo("WD-1");
    assertThat(byChild.lines()).hasSize(1);
    assertThat(byChild.lines().getFirst().splitSeq()).isEqualTo(1);
    assertThat(byChild.lines().getFirst().kolName()).isEqualTo("Creator");
    assertThat(byChild.children()).hasSize(1);
    assertThat(byChild.children().getFirst().kolCode()).isEqualTo("K100");

    OrderSplitDTO byParent = service.preview(10L);
    assertThat(byParent.children()).hasSize(1);
  }

  @Test
  void shouldRejectPreviewWhenMissingOrOutsideOwnScope() {
    when(orders.selectById(99L)).thenReturn(null);
    assertThatThrownBy(() -> service.preview(99L))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_NOT_FOUND);

    OrderDO parent = parent();
    when(orders.selectById(10L)).thenReturn(parent);
    AccountDTO own = mock(AccountDTO.class);
    when(own.ownScope()).thenReturn(true);
    when(current.user()).thenReturn(own);
    assertThatThrownBy(() -> service.preview(10L))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.AUTH_FORBIDDEN);

    OrderDO child = child(20L, 1, 100L, "ATTRIBUTED");
    when(orders.selectById(20L)).thenReturn(child);
    when(orders.selectById(10L)).thenReturn(null);
    assertThatThrownBy(() -> service.preview(20L))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_NOT_FOUND);
  }

  @Test
  void shouldSplitSingleCreatorGroupDirectlyOnParent() {
    OrderDO parent = parent();
    parent.setAttributionStatus("UNMATCHED");
    OrderItemDO line = line(20L);
    line.setPayAmount(new BigDecimal("100.00"));
    when(orders.selectOne(any())).thenReturn(parent);
    when(family.itemsOf(10L)).thenReturn(List.of(line));
    when(kols.listByIds(any()))
        .thenReturn(List.of(new KolRefDTO(100L, "K100", "Creator", true, 77L)));
    when(ownership.bdAt(100L, PAID)).thenReturn(77L);
    when(attribution.manualKolItemId(parent, line, 100L)).thenReturn(999L);
    when(orders.selectById(10L)).thenReturn(parent);
    when(family.childrenOf(10L)).thenReturn(List.of());
    when(family.allItems(parent)).thenReturn(List.of(line));
    when(family.displayOrderNo(parent)).thenReturn("WD-1");

    TestTransactions.template()
        .executeWithoutResult(
            tx -> service.split(10L, List.of(target(20L, 100L)), "single creator"));

    assertThat(parent.getAttributionStatus()).isEqualTo("ATTRIBUTED");
    assertThat(parent.getKolId()).isEqualTo(100L);
    assertThat(parent.getBdUserId()).isEqualTo(77L);
    assertThat(line.getAttributionType()).isEqualTo(2);
    assertThat(line.getKolId()).isEqualTo(100L);
    assertThat(line.getKolItemId()).isEqualTo(999L);
    assertThat(line.getOrderId()).isEqualTo(10L);
    verify(commissionSync).sync(parent, List.of(line));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 10L, null));
  }

  @Test
  void shouldSplitSingleNonKolGroupDirectlyOnParent() {
    OrderDO parent = parent();
    parent.setAttributionStatus("UNMATCHED");
    OrderItemDO line = line(20L);
    line.setPayAmount(new BigDecimal("100.00"));
    when(orders.selectOne(any())).thenReturn(parent);
    when(family.itemsOf(10L)).thenReturn(List.of(line));
    when(orders.selectById(10L)).thenReturn(parent);
    when(family.childrenOf(10L)).thenReturn(List.of());
    when(family.allItems(parent)).thenReturn(List.of(line));
    when(family.displayOrderNo(parent)).thenReturn("WD-1");
    when(attribution.manualKolItemId(parent, line, null)).thenReturn(null);

    TestTransactions.template()
        .executeWithoutResult(
            tx -> service.split(10L, List.of(new OrderSplitTarget(20L, null, true)), "non kol"));

    assertThat(parent.getAttributionStatus()).isEqualTo("NON_KOL");
    assertThat(parent.getKolId()).isNull();
    assertThat(parent.getBdUserId()).isNull();
    assertThat(line.getAttributionType()).isEqualTo(3);
    assertThat(line.getKolItemId()).isNull();
    assertThat(line.getManualReason()).isEqualTo("non kol");
    verify(commissionSync).sync(parent, List.of(line));
  }

  @Test
  void shouldCreateChildOrdersForMultipleGroups() {
    OrderDO parent = parent();
    parent.setFreight(new BigDecimal("10.00"));
    parent.setTotalAmount(new BigDecimal("110.00"));
    parent.setDiscount(new BigDecimal("10.00"));
    OrderItemDO auto = line(20L);
    auto.setPayAmount(new BigDecimal("60.00"));
    auto.setKolId(100L);
    auto.setKolItemId(300L);
    auto.setProductId(8L);
    auto.setAttributionType(4);
    OrderItemDO unmatched = line(21L);
    unmatched.setPayAmount(new BigDecimal("40.00"));
    List<OrderDO> children = new ArrayList<>();
    when(orders.selectOne(any())).thenReturn(parent);
    when(orders.maxSplitSeq(10L)).thenReturn(0);
    when(orders.insert(any(OrderDO.class)))
        .thenAnswer(
            invocation -> {
              OrderDO child = invocation.getArgument(0);
              child.setId(200L + children.size());
              children.add(child);
              return 1;
            });
    when(family.itemsOf(10L)).thenReturn(List.of(auto, unmatched));
    when(family.childrenOf(10L)).thenAnswer(invocation -> List.copyOf(children));
    when(family.allItems(any())).thenReturn(List.of(auto, unmatched));
    when(family.displayOrderNo(any()))
        .thenAnswer(
            invocation -> {
              OrderDO order = invocation.getArgument(0);
              return order.getSourceWeidianOrderId() == null
                  ? order.getWeidianOrderId()
                  : order.getSourceWeidianOrderId();
            });
    when(kols.listByIds(any()))
        .thenReturn(List.of(new KolRefDTO(100L, "K100", "Creator", true, 77L)));
    when(ownership.bdAt(100L, PAID)).thenReturn(77L);
    when(attribution.manualKolItemId(parent, auto, 100L)).thenReturn(300L);

    TestTransactions.template()
        .executeWithoutResult(
            tx ->
                service.split(
                    10L,
                    List.of(target(20L, 100L), new OrderSplitTarget(21L, null, true)),
                    "multi creator"));

    assertThat(parent.getAttributionStatus()).isEqualTo("SPLIT");
    assertThat(parent.getKolId()).isNull();
    assertThat(parent.getBdUserId()).isNull();
    assertThat(children).hasSize(2);
    OrderDO kolChild = children.get(0);
    OrderDO nonKolChild = children.get(1);
    assertThat(kolChild.getAttributionStatus()).isEqualTo("ATTRIBUTED");
    assertThat(kolChild.getKolId()).isEqualTo(100L);
    assertThat(kolChild.getBdUserId()).isEqualTo(77L);
    assertThat(kolChild.getPayAmount()).isEqualByComparingTo("60.00");
    assertThat(kolChild.getFreight()).isEqualByComparingTo("6.00");
    assertThat(kolChild.getParentOrderId()).isEqualTo(10L);
    assertThat(kolChild.getSourceWeidianOrderId()).isEqualTo("WD-1");
    assertThat(nonKolChild.getAttributionStatus()).isEqualTo("NON_KOL");
    assertThat(nonKolChild.getKolId()).isNull();
    assertThat(nonKolChild.getPayAmount()).isEqualByComparingTo("40.00");
    assertThat(auto.getOrderId()).isEqualTo(kolChild.getId());
    assertThat(auto.getAttributionType()).isEqualTo(1);
    assertThat(auto.getManualReason()).isNull();
    assertThat(unmatched.getOrderId()).isEqualTo(nonKolChild.getId());
    assertThat(unmatched.getAttributionType()).isEqualTo(3);
    assertThat(unmatched.getKolId()).isNull();
    assertThat(unmatched.getManualReason()).isEqualTo("multi creator");
    verify(commissionSync).syncFamily(10L);
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 10L, null));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, kolChild.getId(), null));
  }

  @Test
  void shouldResplitMoveLinesAndDeleteObsoleteChildren() {
    OrderDO parent = parent();
    parent.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
    OrderDO childA = child(20L, 1, 100L, "ATTRIBUTED");
    OrderDO childB = child(21L, 2, 200L, "ATTRIBUTED");
    OrderDO childU = child(22L, 3, null, "UNMATCHED");
    OrderItemDO lineA = line(30L);
    lineA.setOrderId(20L);
    lineA.setKolId(100L);
    lineA.setAttributionType(1);
    lineA.setPayAmount(new BigDecimal("60.00"));
    OrderItemDO lineB = line(31L);
    lineB.setOrderId(21L);
    lineB.setKolId(200L);
    lineB.setAttributionType(2);
    lineB.setManualReason("old");
    lineB.setPayAmount(new BigDecimal("20.00"));
    OrderItemDO lineC = line(32L);
    lineC.setOrderId(22L);
    lineC.setPayAmount(new BigDecimal("20.00"));
    List<OrderDO> children = new ArrayList<>(List.of(childA, childB, childU));
    when(orders.selectOne(any())).thenReturn(parent);
    when(family.isSplitParent(parent)).thenReturn(true);
    when(orders.selectList(any())).thenReturn(List.of(childA, childB, childU));
    when(family.allItems(parent)).thenReturn(List.of(lineA, lineB, lineC));
    when(orders.maxSplitSeq(10L)).thenReturn(3);
    when(orders.insert(any(OrderDO.class)))
        .thenAnswer(
            invocation -> {
              OrderDO child = invocation.getArgument(0);
              child.setId(201L + (children.size() - 3));
              children.add(child);
              return 1;
            });
    when(orders.deleteById(any(Long.class))).thenReturn(1);
    when(items.selectCount(any())).thenReturn(0L);
    when(family.childrenOf(10L)).thenAnswer(invocation -> List.copyOf(children));
    when(family.displayOrderNo(any()))
        .thenAnswer(
            invocation -> {
              OrderDO order = invocation.getArgument(0);
              return order.getSourceWeidianOrderId() == null
                  ? order.getWeidianOrderId()
                  : order.getSourceWeidianOrderId();
            });
    when(kols.listByIds(any()))
        .thenReturn(
            List.of(
                new KolRefDTO(100L, "K100", "A", true, 77L),
                new KolRefDTO(300L, "K300", "B", true, 88L)));
    when(ownership.bdAt(300L, PAID)).thenReturn(88L);
    when(attribution.manualKolItemId(parent, lineB, 300L)).thenReturn(888L);

    TestTransactions.template()
        .executeWithoutResult(
            tx ->
                service.resplit(
                    10L,
                    List.of(
                        target(30L, 100L),
                        target(31L, 300L),
                        new OrderSplitTarget(32L, null, true)),
                    "re-split"));

    assertThat(parent.getAttributionStatus()).isEqualTo(OrderFamilyResolver.STATUS_SPLIT);
    assertThat(childA.getKolId()).isEqualTo(100L);
    assertThat(lineA.getOrderId()).isEqualTo(20L);
    assertThat(lineA.getAttributionType()).isEqualTo(1);
    OrderDO newKolChild = children.get(3);
    OrderDO nonKolChild = children.get(4);
    assertThat(newKolChild.getKolId()).isEqualTo(300L);
    assertThat(newKolChild.getAttributionStatus()).isEqualTo("ATTRIBUTED");
    assertThat(lineB.getOrderId()).isEqualTo(newKolChild.getId());
    assertThat(lineB.getAttributionType()).isEqualTo(2);
    assertThat(lineB.getKolId()).isEqualTo(300L);
    assertThat(lineB.getKolItemId()).isEqualTo(888L);
    assertThat(lineB.getManualReason()).isEqualTo("re-split");
    assertThat(nonKolChild.getAttributionStatus()).isEqualTo("NON_KOL");
    assertThat(lineC.getOrderId()).isEqualTo(nonKolChild.getId());
    assertThat(lineC.getAttributionType()).isEqualTo(3);
    verify(orders).deleteById(21L);
    verify(orders).deleteById(22L);
    verify(orders, never()).deleteById(20L);
    verify(commissionSync).syncFamily(10L);
  }

  @Test
  void shouldCollapseSplitFamilyBackToSingleParentGroup() {
    OrderDO parent = parent();
    parent.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
    OrderDO childA = child(20L, 1, 100L, "ATTRIBUTED");
    OrderDO childB = child(21L, 2, 200L, "ATTRIBUTED");
    OrderItemDO lineA = line(30L);
    lineA.setOrderId(20L);
    lineA.setKolId(100L);
    lineA.setAttributionType(1);
    lineA.setPayAmount(new BigDecimal("60.00"));
    OrderItemDO lineB = line(31L);
    lineB.setOrderId(21L);
    lineB.setKolId(200L);
    lineB.setAttributionType(2);
    lineB.setPayAmount(new BigDecimal("40.00"));
    when(orders.selectOne(any())).thenReturn(parent);
    when(family.isSplitParent(parent)).thenReturn(true);
    when(orders.selectList(any())).thenReturn(List.of(childA, childB));
    when(family.allItems(parent)).thenReturn(List.of(lineA, lineB));
    when(items.selectCount(any())).thenReturn(0L);
    when(orders.selectById(10L)).thenReturn(parent);
    when(family.childrenOf(10L)).thenReturn(List.of());
    when(family.displayOrderNo(parent)).thenReturn("WD-1");
    when(ownership.bdAt(100L, PAID)).thenReturn(77L);
    when(kols.listByIds(any())).thenReturn(List.of(new KolRefDTO(100L, "K100", "A", true, 77L)));
    when(attribution.manualKolItemId(parent, lineB, 100L)).thenReturn(999L);

    TestTransactions.template()
        .executeWithoutResult(
            tx -> service.resplit(10L, List.of(target(30L, 100L), target(31L, 100L)), "merge"));

    assertThat(parent.getAttributionStatus()).isEqualTo("ATTRIBUTED");
    assertThat(parent.getKolId()).isEqualTo(100L);
    assertThat(parent.getBdUserId()).isEqualTo(77L);
    assertThat(lineA.getOrderId()).isEqualTo(10L);
    assertThat(lineB.getOrderId()).isEqualTo(10L);
    assertThat(lineB.getAttributionType()).isEqualTo(2);
    assertThat(lineB.getKolItemId()).isEqualTo(999L);
    verify(orders).deleteById(20L);
    verify(orders).deleteById(21L);
    verify(commissionSync).sync(parent, List.of(lineA, lineB));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 10L, null));
  }

  @Test
  void shouldRejectInvalidResplitStateAndUnpaidParent() {
    OrderDO normal = parent();
    when(orders.selectOne(any())).thenReturn(normal);
    assertThatThrownBy(() -> service.resplit(10L, List.of(target(20L, 100L)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.ORDER_SPLIT_STATE_CONFLICT);

    OrderDO split = parent();
    split.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
    split.setPayTime(null);
    when(orders.selectOne(any())).thenReturn(split);
    when(family.isSplitParent(split)).thenReturn(true);
    assertThatThrownBy(() -> service.resplit(10L, List.of(target(20L, 100L)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.COMMON_CONFLICT);

    OrderDO child = child(20L, 1, 100L, "ATTRIBUTED");
    when(orders.selectOne(any())).thenReturn(child);
    assertThatThrownBy(() -> service.split(20L, List.of(target(30L, 100L)), "reason"))
        .isInstanceOf(BusinessException.class)
        .extracting(e -> ((BusinessException) e).getErrorCode())
        .isEqualTo(ErrorCode.ORDER_SPLIT_STATE_CONFLICT);
  }

  private static OrderDO parent() {
    OrderDO order = new OrderDO();
    order.setId(10L);
    order.setShopId(5L);
    order.setTenantId(1L);
    order.setWeidianOrderId("WD-1");
    order.setAttributionStatus("CONFLICT");
    order.setPayTime(PAID);
    order.setPayAmount(new BigDecimal("100.00"));
    order.setFreight(BigDecimal.ZERO);
    order.setTotalAmount(new BigDecimal("100.00"));
    order.setDiscount(BigDecimal.ZERO);
    return order;
  }

  private static OrderDO child(long id, int seq, Long kolId, String status) {
    OrderDO order = new OrderDO();
    order.setId(id);
    order.setShopId(5L);
    order.setTenantId(1L);
    order.setParentOrderId(10L);
    order.setWeidianOrderId("WD-1-" + seq);
    order.setSourceWeidianOrderId("WD-1");
    order.setSplitSeq(seq);
    order.setKolId(kolId);
    order.setAttributionStatus(status);
    order.setPayTime(PAID);
    return order;
  }

  private static OrderItemDO line(long id) {
    OrderItemDO item = new OrderItemDO();
    item.setId(id);
    item.setOrderId(10L);
    item.setPayAmount(BigDecimal.ZERO);
    return item;
  }

  private static OrderSplitTarget target(long itemId, Long kolId) {
    return new OrderSplitTarget(itemId, kolId, false);
  }
}
