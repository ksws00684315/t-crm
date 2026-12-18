package com.tcrm.admin.order.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tcrm.admin.kol.api.KolApi;
import com.tcrm.admin.kol.api.KolOwnershipApi;
import com.tcrm.admin.kol.api.KolRefDTO;
import com.tcrm.admin.order.mapper.OrderItemMapper;
import com.tcrm.admin.order.mapper.OrderMapper;
import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import com.tcrm.admin.security.api.AccountDTO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Instant;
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
