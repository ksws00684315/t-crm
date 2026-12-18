package com.tcrm.admin.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.tcrm.admin.order.api.OrderItemsCommissionEvent;
import com.tcrm.admin.order.mapper.OrderMapper;
import com.tcrm.admin.order.mapper.OrderSettlementFlowMapper;
import com.tcrm.admin.order.mapper.RefundMapper;
import com.tcrm.admin.order.model.OrderDO;
import com.tcrm.admin.order.model.OrderItemDO;
import com.tcrm.admin.order.model.OrderSettlementFlowDO;
import com.tcrm.admin.order.model.RefundDO;
import com.tcrm.admin.shared.TestTransactions;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

/** Unit tests of the order-side commission facts event (design §4.8.1, task 76 wiring). */
class OrderCommissionSyncTest {
  private static final Instant PAY_TIME = Instant.parse("2026-10-10T08:00:00Z");
  private static final Instant SETTLED = Instant.parse("2026-10-20T08:00:00Z");
  private static final String REMOTE_ORDER_ID = "WD-76-1";

  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final RefundMapper refunds = mock(RefundMapper.class);
  private final OrderSettlementFlowMapper flows = mock(OrderSettlementFlowMapper.class);
  private final OrderMapper orders = mock(OrderMapper.class);
  private final OrderFamilyResolver family = mock(OrderFamilyResolver.class);
  private final OrderCommissionSync sync =
      new OrderCommissionSync(events, refunds, flows, orders, family);

  @BeforeAll
  static void metadata() {
    for (var type :
        List.of(OrderDO.class, OrderItemDO.class, RefundDO.class, OrderSettlementFlowDO.class)) {
      TableInfoHelper.initTableInfo(
          new MapperBuilderAssistant(new MybatisConfiguration(), ""), type);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldAccrueFromPayAmountWithoutFlowsAndMarkAfterSales() {
    when(refunds.selectList(any(LambdaQueryWrapper.class)))
        .thenReturn(List.of(refund(9001L, "PROCESSING")));
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO order = order(null);
    OrderItemDO item = item(9001L, 101L, 1, "12.34", "60.00");
    TestTransactions.template().executeWithoutResult(status -> sync.sync(order, List.of(item)));
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    OrderItemsCommissionEvent event = captor.getValue();
    assertThat(event.payTime()).isEqualTo(PAY_TIME);
    OrderItemsCommissionEvent.ItemFacts facts = event.items().getFirst();
    // Paid, no matched settlement flow yet: the basis is the pay amount, unconfirmed (task 81).
    assertThat(facts.basisCny()).isEqualByComparingTo("60.00");
    assertThat(facts.basisCheckReason()).isEqualTo("NO_SETTLEMENT");
    assertThat(facts.basisIncludesRefund()).isFalse();
    assertThat(facts.successfulRefundCny()).isEqualByComparingTo("12.34");
    assertThat(facts.kolId()).isEqualTo(101L);
    assertThat(facts.attributionType()).isEqualTo(1);
    assertThat(facts.afterSales()).isTrue();
    assertThat(facts.settlementState()).isEqualTo("UNSETTLED");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldMarkEveryLineAfterSalesWhenOneLineHasAnOpenRefund() {
    // Task 113 (定稿 §2.1): one order belongs to one creator, so an open refund on line 9001 puts
    // the whole order in after-sales, line 9002 included; the order stays verified.
    when(refunds.selectList(any(LambdaQueryWrapper.class)))
        .thenReturn(List.of(refund(9001L, "UNKNOWN")));
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO order = order(null);
    TestTransactions.template()
        .executeWithoutResult(
            status ->
                sync.sync(
                    order,
                    List.of(
                        item(9001L, 101L, 1, null, "60.00"), item(9002L, 101L, 1, null, "40.00"))));
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    assertThat(captor.getValue().items())
        .extracting(OrderItemsCommissionEvent.ItemFacts::afterSales)
        .containsExactly(true, true);
    assertThat(captor.getValue().items())
        .extracting(OrderItemsCommissionEvent.ItemFacts::basisCheckReason)
        .containsOnly("NO_SETTLEMENT");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldBlockReleaseWhenSettlementRefundHasNoItemEvidence() {
    // Goods income 6.00 matches pay 6.00; the flows show a refund 0.60 that no CRM record has.
    // The gap blocks release while the basis stays the pay amount.
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString()))
        .thenReturn(
            List.of(
                flow("收入", "货款收入", "600", SETTLED, SettlementBasisCalculator.QUERY_INCOME_DETAIL),
                flow("支出", "退款", "-60", SETTLED, SettlementBasisCalculator.QUERY_INCOME_DETAIL)));
    OrderDO order = order(SETTLED);
    order.setPayAmount(new BigDecimal("6.00"));
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order, List.of(item(9001L, 101L, 1, null, "6.00"))));
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    OrderItemsCommissionEvent.ItemFacts facts = captor.getValue().items().getFirst();
    assertThat(facts.basisCny()).isEqualByComparingTo("6.00");
    assertThat(facts.basisIncludesRefund()).isFalse();
    assertThat(facts.successfulRefundCny()).isEqualByComparingTo("0.00");
    assertThat(facts.afterSales()).isTrue();
    assertThat(facts.basisCheckReason()).isNull();
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldQueryOpenAndUnallocatedSuccessfulRefunds() {
    // A successful refund blocks only when its product line is unknown.
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order(null), List.of(item(9001L, 101L, 1, null, "6.00"))));
    ArgumentCaptor<LambdaQueryWrapper<RefundDO>> captor =
        ArgumentCaptor.forClass(LambdaQueryWrapper.class);
    verify(refunds).selectList(captor.capture());
    LambdaQueryWrapper<RefundDO> wrapper = captor.getValue();
    assertThat(wrapper.getSqlSegment()).contains("refund_status IN");
    assertThat(wrapper.getParamNameValuePairs().values())
        .contains("PROCESSING", "UNKNOWN", "SUCCESS");
    assertThat(wrapper.getSqlSegment()).contains("order_item_id IS NULL");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldPassSettledTimeAsConfirmedState() {
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order(SETTLED), List.of(item(9001L, 101L, 1, null, null))));
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    OrderItemsCommissionEvent.ItemFacts facts = captor.getValue().items().getFirst();
    assertThat(facts.settlementState()).isEqualTo("CONFIRMED");
    assertThat(facts.settlementTime()).isEqualTo(SETTLED);
    assertThat(facts.afterSales()).isFalse();
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldNotPassReceiveTimeAsCompletedTime() {
    // L-052 (owner 2026-11-03): the Weidian API has no trade-completion field (task 75 probe), so
    // completedTime stays null even when receive_time is set — an order carrying only
    // receive_time must not flip the rule to FALLBACK; release stays CONFIRMED at settlement.
    OrderDO order = order(SETTLED);
    order.setReceiveTime(Instant.parse("2026-11-05T00:00:00Z"));
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order, List.of(item(9001L, 101L, 1, null, null))));
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    OrderItemsCommissionEvent.ItemFacts facts = captor.getValue().items().getFirst();
    assertThat(facts.completedTime()).isNull();
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldPublishGoodsIncomeBasisWithSettlementTimeIgnoringFees() {
    // Hand-computed (amounts in fen, the default unit constant): goods income 600 -> 6.00 CNY
    // matches pay 6.00; fee -4 (-0.04 CNY) never enters the basis (task 81). Lines pay 4.00 +
    // 2.00: 6.00 x 4/6 = 4.00; 6.00 x 2/6 = 2.00; tail 0.00.
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString()))
        .thenReturn(
            List.of(
                flow("收入", "货款收入", "600", SETTLED, SettlementBasisCalculator.QUERY_INCOME_DETAIL),
                flow("支出", "交易手续费", "-4", SETTLED, SettlementBasisCalculator.QUERY_INCOME_DETAIL)));
    OrderDO order = order(null);
    order.setPayAmount(new BigDecimal("6.00"));
    TestTransactions.template()
        .executeWithoutResult(
            status ->
                sync.sync(
                    order,
                    List.of(
                        item(9001L, 101L, 1, null, "4.00"), item(9002L, 101L, 1, null, "2.00"))));
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    List<OrderItemsCommissionEvent.ItemFacts> facts = captor.getValue().items();
    assertThat(facts.get(0).basisCny()).isEqualByComparingTo("4.00");
    assertThat(facts.get(1).basisCny()).isEqualByComparingTo("2.00");
    assertThat(facts.get(0).basisIncludesRefund()).isFalse();
    assertThat(facts.get(0).settlementState()).isEqualTo("CONFIRMED");
    assertThat(facts.get(0).settlementTime()).isEqualTo(SETTLED);
    assertThat(facts.get(0).basisCheckReason()).isNull();
    // The goods-income settlement time lands on crm_order.settled_time via a targeted update.
    verify(orders).update(org.mockito.ArgumentMatchers.isNull(), any(Wrapper.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldNotRewriteOrderColumnsWhenOutcomeUnchanged() {
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO order = order(null);
    order.setCommissionBasisReason("NO_SETTLEMENT");
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order, List.of(item(9001L, 101L, 1, null, "60.00"))));
    verify(orders, never()).update(org.mockito.ArgumentMatchers.isNull(), any(Wrapper.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldClearSettledTimeWhenConfirmationBecomesIncomeMismatch() {
    // L-038: the order was confirmed (settled_time set); the goods income now differs from the pay
    // amount. The confirmation no longer holds, so the stale time is cleared on crm_order. The
    // lines were never released from it: the facts already say UNSETTLED with no time.
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString()))
        .thenReturn(
            List.of(
                flow(
                    "收入", "货款收入", "5000", SETTLED, SettlementBasisCalculator.QUERY_INCOME_DETAIL)));
    OrderDO order = order(SETTLED);
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order, List.of(item(9001L, 101L, 1, null, "60.00"))));
    ArgumentCaptor<Wrapper<OrderDO>> update = ArgumentCaptor.forClass(Wrapper.class);
    verify(orders).update(org.mockito.ArgumentMatchers.isNull(), update.capture());
    assertThat(((LambdaUpdateWrapper<OrderDO>) update.getValue()).getSqlSet())
        .contains("settled_time");
    assertThat(((LambdaUpdateWrapper<OrderDO>) update.getValue()).getParamNameValuePairs().values())
        .containsNull();
    assertThat(order.getSettledTime()).isNull();
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    OrderItemsCommissionEvent.ItemFacts facts = captor.getValue().items().getFirst();
    assertThat(facts.basisCheckReason()).isEqualTo("INCOME_MISMATCH");
    assertThat(facts.settlementState()).isEqualTo("UNSETTLED");
    assertThat(facts.settlementTime()).isNull();
    assertThat(facts.basisCny()).isEqualByComparingTo("60.00");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldKeepSettledTimeWhenThisRoundHasNoIncomeFlows() {
    // L-038: no INCOME_DETAIL flow is a round without settlement data, not an invalid
    // confirmation: the time stays, only the basis reason may be refreshed.
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO order = order(SETTLED);
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order, List.of(item(9001L, 101L, 1, null, "60.00"))));
    assertThat(order.getSettledTime()).isEqualTo(SETTLED);
    ArgumentCaptor<Wrapper<OrderDO>> update = ArgumentCaptor.forClass(Wrapper.class);
    verify(orders).update(org.mockito.ArgumentMatchers.isNull(), update.capture());
    assertThat(((LambdaUpdateWrapper<OrderDO>) update.getValue()).getSqlSet())
        .doesNotContain("settled_time");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldKeepSettledTimeWhenBasisCannotBeComputed() {
    // L-038: MULTIPLE_KOLS / ALLOCATION_FAILED say nothing about the settlement confirmation.
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString()))
        .thenReturn(
            List.of(
                flow(
                    "收入", "货款收入", "5000", SETTLED, SettlementBasisCalculator.QUERY_INCOME_DETAIL)));
    OrderDO order = order(SETTLED);
    TestTransactions.template()
        .executeWithoutResult(
            status ->
                sync.sync(
                    order,
                    List.of(
                        item(9001L, 101L, 1, null, "30.00"), item(9002L, 202L, 1, null, "30.00"))));
    assertThat(order.getSettledTime()).isEqualTo(SETTLED);
    assertThat(order.getCommissionBasisReason()).isEqualTo("MULTIPLE_KOLS");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldKeepSettledTimeForOrderClosedAfterPayment() {
    // L-038: the zero-basis shortcut says nothing about the confirmation, so the time stays.
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO order = order(SETTLED);
    order.setOrderStatus("CLOSED");
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order, List.of(item(9001L, 101L, 1, null, "60.00"))));
    assertThat(order.getSettledTime()).isEqualTo(SETTLED);
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldKeepAnOversizedUnmatchedRefundOutOfItemAmounts() {
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString()))
        .thenReturn(
            List.of(
                flow("收入", "货款收入", "600", SETTLED, SettlementBasisCalculator.QUERY_INCOME_DETAIL),
                flow("支出", "退款", "-1000", SETTLED, SettlementBasisCalculator.QUERY_INCOME_DETAIL)));
    OrderDO order = order(SETTLED);
    order.setPayAmount(new BigDecimal("6.00"));
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order, List.of(item(9001L, 101L, 1, null, "6.00"))));
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    assertThat(captor.getValue().items().getFirst().successfulRefundCny())
        .isEqualByComparingTo("0.00");
    assertThat(captor.getValue().items().getFirst().afterSales()).isTrue();
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldMarkUnpaidOrderLinesAsUnpaidNotUnverified() {
    // Task 81 PR review (2026-10-30, M2): an unpaid order is not a verification issue, so its lines
    // carry the UNPAID state that the unverified counts exclude.
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO order = order(null);
    order.setPayTime(null);
    TestTransactions.template()
        .executeWithoutResult(
            status -> sync.sync(order, List.of(item(9001L, 101L, 1, null, "6.00"))));
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    OrderItemsCommissionEvent.ItemFacts facts = captor.getValue().items().getFirst();
    assertThat(facts.settlementState()).isEqualTo("UNPAID");
    assertThat(facts.basisCny()).isNull();
  }

  @Test
  void shouldSkipEmptyPayloads() {
    TestTransactions.template()
        .executeWithoutResult(
            status -> {
              sync.sync(null, List.of(item(9001L, 101L, 1, null, null)));
              sync.sync(order(null), List.of());
            });
    verifyNoInteractions(events);
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldSyncANormalOrderThroughTheFamilyEntryWithoutChange() {
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO order = order(null);
    when(orders.selectById(order.getId())).thenReturn(order);
    when(family.rootOf(order)).thenReturn(order);
    when(family.childrenOf(order.getId())).thenReturn(List.of());
    when(family.itemsOf(order.getId())).thenReturn(List.of(item(9001L, 101L, 1, null, "60.00")));

    TestTransactions.template().executeWithoutResult(status -> sync.syncFamily(order.getId()));

    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events).publishEvent(captor.capture());
    assertThat(captor.getValue().orderId()).isEqualTo(5001L);
    // Same single-order facts as sync(): the basis is the pay amount, unconfirmed without flows.
    assertThat(captor.getValue().items().getFirst().basisCny()).isEqualByComparingTo("60.00");
    assertThat(captor.getValue().items().getFirst().basisCheckReason()).isEqualTo("NO_SETTLEMENT");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldPublishOneEventPerChildFromTheWholeFamilyBasis() {
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    // The flows hang on the parent's real order number and confirm the whole family.
    when(flows.listByRemoteOrderId(anyLong(), anyString()))
        .thenReturn(
            List.of(
                flow(
                    "收入", "货款收入", "6000", SETTLED, SettlementBasisCalculator.QUERY_INCOME_DETAIL)));
    OrderDO root = order(null);
    root.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
    OrderDO childA = child(6001L, 101L, "40.00");
    OrderDO childB = child(6002L, 202L, "20.00");
    when(orders.selectById(root.getId())).thenReturn(root);
    when(family.rootOf(root)).thenReturn(root);
    when(family.childrenOf(root.getId())).thenReturn(List.of(childA, childB));
    OrderItemDO lineA = item(9001L, 101L, 1, null, "40.00");
    lineA.setOrderId(6001L);
    OrderItemDO lineB = item(9002L, 202L, 1, null, "20.00");
    lineB.setOrderId(6002L);
    when(family.allItems(root)).thenReturn(List.of(lineA, lineB));

    TestTransactions.template().executeWithoutResult(status -> sync.syncFamily(root.getId()));

    // The parent itself carries no lines: exactly one event per child.
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events, times(2)).publishEvent(captor.capture());
    List<OrderItemsCommissionEvent> eventsOf = captor.getAllValues();
    assertThat(eventsOf)
        .extracting(OrderItemsCommissionEvent::orderId)
        .containsExactly(6001L, 6002L);
    // Hand-computed: the parent's 60.00 allocated once over all lines: 40.00 + 20.00, confirmed.
    assertThat(eventsOf.get(0).items()).hasSize(1);
    assertThat(eventsOf.get(0).items().getFirst().orderItemId()).isEqualTo(9001L);
    assertThat(eventsOf.get(0).items().getFirst().basisCny()).isEqualByComparingTo("40.00");
    assertThat(eventsOf.get(0).items().getFirst().settlementState()).isEqualTo("CONFIRMED");
    assertThat(eventsOf.get(0).items().getFirst().settlementTime()).isEqualTo(SETTLED);
    assertThat(eventsOf.get(1).items().getFirst().basisCny()).isEqualByComparingTo("20.00");
    // Both children share the parent's pay time and the parent-level settlement confirmation.
    assertThat(eventsOf.get(0).payTime()).isEqualTo(PAY_TIME);
    assertThat(eventsOf.get(1).payTime()).isEqualTo(PAY_TIME);
    // The flows were read from the parent's real order number, never a synthetic child number.
    verify(flows).listByRemoteOrderId(30L, REMOTE_ORDER_ID);
    // settled_time and the reason land on the parent and on every child.
    assertThat(root.getSettledTime()).isEqualTo(SETTLED);
    assertThat(childA.getSettledTime()).isEqualTo(SETTLED);
    assertThat(childB.getSettledTime()).isEqualTo(SETTLED);
    verify(orders, times(3)).update(org.mockito.ArgumentMatchers.isNull(), any(Wrapper.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldResolveTheFamilyFromAnyChildOrderId() {
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO root = order(null);
    root.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
    OrderDO childA = child(6001L, 101L, "60.00");
    OrderDO childB = child(6002L, 202L, "0.00");
    when(orders.selectById(6001L)).thenReturn(childA);
    when(family.rootOf(childA)).thenReturn(root);
    when(family.childrenOf(root.getId())).thenReturn(List.of(childA, childB));
    OrderItemDO lineA = item(9001L, 101L, 1, null, "40.00");
    lineA.setOrderId(6001L);
    OrderItemDO lineB = item(9002L, 202L, 1, null, "20.00");
    lineB.setOrderId(6002L);
    when(family.allItems(root)).thenReturn(List.of(lineA, lineB));

    TestTransactions.template().executeWithoutResult(status -> sync.syncFamily(6001L));

    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events, times(2)).publishEvent(captor.capture());
    // Basis from the parent's 60.00, never re-allocated from the child's own amounts.
    assertThat(captor.getAllValues().get(0).items().getFirst().basisCny())
        .isEqualByComparingTo("40.00");
    assertThat(captor.getAllValues().get(1).items().getFirst().basisCny())
        .isEqualByComparingTo("20.00");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldBlockEveryChildWhenTheParentCarriesAnUnlinkableRefund() {
    // A successful refund on the parent without a product line cannot be tied to a child: it
    // blocks the whole family (task 188), while its basis stays verified.
    when(refunds.selectList(any(LambdaQueryWrapper.class)))
        .thenReturn(List.of(refund(null, "SUCCESS")));
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO root = order(null);
    root.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
    OrderDO childA = child(6001L, 101L, "40.00");
    OrderDO childB = child(6002L, 202L, "20.00");
    when(orders.selectById(root.getId())).thenReturn(root);
    when(family.rootOf(root)).thenReturn(root);
    when(family.childrenOf(root.getId())).thenReturn(List.of(childA, childB));
    OrderItemDO lineA = item(9001L, 101L, 1, null, "40.00");
    lineA.setOrderId(6001L);
    OrderItemDO lineB = item(9002L, 202L, 1, null, "20.00");
    lineB.setOrderId(6002L);
    when(family.allItems(root)).thenReturn(List.of(lineA, lineB));

    TestTransactions.template().executeWithoutResult(status -> sync.syncFamily(root.getId()));

    ArgumentCaptor<LambdaQueryWrapper<RefundDO>> wrapper =
        ArgumentCaptor.forClass(LambdaQueryWrapper.class);
    verify(refunds).selectList(wrapper.capture());
    // Rendering the segment fills the lazy params; the query then covers the whole family.
    assertThat(wrapper.getValue().getSqlSegment()).contains("refund_status IN");
    assertThat(wrapper.getValue().getParamNameValuePairs().values()).contains(5001L, 6001L, 6002L);
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events, times(2)).publishEvent(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(OrderItemsCommissionEvent::items)
        .allSatisfy(
            items ->
                assertThat(items)
                    .extracting(OrderItemsCommissionEvent.ItemFacts::afterSales)
                    .containsOnly(true));
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldNotBlockTheFamilyWhenRefundsAreRoutedToChildLines() {
    // Refund routing (task 189) re-points a concluded refund to the child line it belongs to: the
    // blocking query — which covers the whole family and only keeps open refunds and successful
    // refunds without a product line — then matches nothing, so nothing is blocked anywhere.
    when(refunds.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of());
    when(flows.listByRemoteOrderId(anyLong(), anyString())).thenReturn(List.of());
    OrderDO root = order(null);
    root.setAttributionStatus(OrderFamilyResolver.STATUS_SPLIT);
    OrderDO childA = child(6001L, 101L, "40.00");
    OrderDO childB = child(6002L, 202L, "20.00");
    when(orders.selectById(root.getId())).thenReturn(root);
    when(family.rootOf(root)).thenReturn(root);
    when(family.childrenOf(root.getId())).thenReturn(List.of(childA, childB));
    OrderItemDO lineA = item(9001L, 101L, 1, null, "40.00");
    lineA.setOrderId(6001L);
    OrderItemDO lineB = item(9002L, 202L, 1, null, "20.00");
    lineB.setOrderId(6002L);
    when(family.allItems(root)).thenReturn(List.of(lineA, lineB));

    TestTransactions.template().executeWithoutResult(status -> sync.syncFamily(root.getId()));

    ArgumentCaptor<LambdaQueryWrapper<RefundDO>> wrapper =
        ArgumentCaptor.forClass(LambdaQueryWrapper.class);
    verify(refunds).selectList(wrapper.capture());
    // Rendering the segment fills the lazy params; the query then covers the whole family and
    // keeps only open refunds and successful ones without a product line.
    assertThat(wrapper.getValue().getSqlSegment()).contains("refund_status IN");
    assertThat(wrapper.getValue().getSqlSegment()).contains("order_item_id IS NULL");
    assertThat(wrapper.getValue().getParamNameValuePairs().values()).contains(5001L, 6001L, 6002L);
    ArgumentCaptor<OrderItemsCommissionEvent> captor =
        ArgumentCaptor.forClass(OrderItemsCommissionEvent.class);
    verify(events, times(2)).publishEvent(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(OrderItemsCommissionEvent::items)
        .allSatisfy(
            items ->
                assertThat(items)
                    .extracting(OrderItemsCommissionEvent.ItemFacts::afterSales)
                    .containsOnly(false));
  }

  @Test
  void shouldIgnoreUnknownOrderIds() {
    when(orders.selectById(404L)).thenReturn(null);
    TestTransactions.template().executeWithoutResult(status -> sync.syncFamily(404L));
    verifyNoInteractions(events, family);
  }

  private static OrderDO order(Instant settledTime) {
    OrderDO order = new OrderDO();
    order.setId(5001L);
    order.setShopId(30L);
    order.setWeidianOrderId(REMOTE_ORDER_ID);
    order.setPayTime(PAY_TIME);
    order.setPayAmount(new BigDecimal("60.00"));
    order.setSettledTime(settledTime);
    return order;
  }

  /** One child of the split family: synthetic number, the real one as its source, same pay time. */
  private static OrderDO child(long id, Long kolId, String payAmount) {
    OrderDO child = new OrderDO();
    child.setId(id);
    child.setShopId(30L);
    child.setParentOrderId(5001L);
    child.setSourceWeidianOrderId(REMOTE_ORDER_ID);
    child.setWeidianOrderId(REMOTE_ORDER_ID + "-" + id);
    child.setPayTime(PAY_TIME);
    child.setPayAmount(new BigDecimal(payAmount));
    child.setKolId(kolId);
    child.setAttributionStatus("ATTRIBUTED");
    return child;
  }

  private static OrderItemDO item(long id, Long kolId, int type, String refund, String pay) {
    OrderItemDO item = new OrderItemDO();
    item.setId(id);
    item.setSubOrderId("SUB-" + id);
    item.setKolId(kolId);
    item.setAttributionType(type);
    item.setProductId(51L);
    item.setRefundAmount(refund == null ? BigDecimal.ZERO.setScale(2) : new BigDecimal(refund));
    item.setPayAmount(pay == null ? BigDecimal.ZERO.setScale(2) : new BigDecimal(pay));
    return item;
  }

  private static OrderSettlementFlowDO flow(
      String tradeType, String subType, String amount, Instant tradeTime, String queryType) {
    OrderSettlementFlowDO flow = new OrderSettlementFlowDO();
    flow.setShopId(30L);
    flow.setWeidianOrderId(REMOTE_ORDER_ID);
    flow.setTradeType(tradeType);
    flow.setTradeSubType(subType);
    flow.setAmountRaw(new BigDecimal(amount));
    flow.setAmountCny(SettlementBasisCalculator.toCny(flow.getAmountRaw()));
    flow.setTradeTime(tradeTime);
    flow.setQueryType(queryType);
    return flow;
  }

  private static RefundDO refund(Long itemId, String status) {
    RefundDO refund = new RefundDO();
    refund.setOrderItemId(itemId);
    refund.setRefundStatus(status);
    return refund;
  }
}
