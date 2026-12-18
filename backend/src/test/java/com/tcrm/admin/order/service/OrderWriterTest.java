package com.tcrm.admin.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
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
import com.tcrm.admin.product.api.KolItemRefDTO;
import com.tcrm.admin.product.api.OrderMappingApi;
import com.tcrm.admin.shared.CurrentTenantResolver;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.shared.TestTransactions;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.json.JsonMapper;

class OrderWriterTest {
  private final OrderMapper orders = mock(OrderMapper.class);
  private final OrderItemMapper items = mock(OrderItemMapper.class);
  private final RefundMapper refunds = mock(RefundMapper.class);
  private final OrderAttribution attribution = mock(OrderAttribution.class);
  private final OrderSettlementFlowMapper settlementFlows = mock(OrderSettlementFlowMapper.class);
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final CurrentTenantResolver tenantResolver = mock(CurrentTenantResolver.class);
  private final OrderFamilyResolver family = mock(OrderFamilyResolver.class);
  private final OrderMappingApi mappings = mock(OrderMappingApi.class);
  private final KolOwnershipApi ownership = mock(KolOwnershipApi.class);
  private final OrderCommissionSync commissionSync =
      new OrderCommissionSync(
          mock(org.springframework.context.ApplicationEventPublisher.class),
          refunds,
          settlementFlows,
          orders,
          new OrderFamilyResolver(orders, items));
  private final OrderWriter writer =
      new OrderWriter(
          orders,
          items,
          refunds,
          attribution,
          commissionSync,
          settlementFlows,
          events,
          tenantResolver,
          family,
          mappings,
          ownership);

  /** Split-family tests run against a mock commission sync so line routing stays isolated. */
  private final OrderCommissionSync splitSync = mock(OrderCommissionSync.class);

  private final OrderWriter splitWriter =
      new OrderWriter(
          orders,
          items,
          refunds,
          attribution,
          splitSync,
          settlementFlows,
          events,
          tenantResolver,
          family,
          mappings,
          ownership);

  @Test
  void shouldMarkFormerStatisticsDay_whenPaymentTimeMoves() {
    when(tenantResolver.currentLoginTenantId()).thenReturn(null);
    var previous = order();
    previous.setPayTime(Instant.parse("2026-11-02T15:00:00Z"));
    var next = order();
    next.setPayTime(Instant.parse("2026-11-02T17:00:00Z"));
    when(orders.selectOne(any())).thenReturn(previous);
    when(items.selectList(any())).thenReturn(List.of());

    TestTransactions.template()
        .executeWithoutResult(status -> writer.save(new OrderPayloadDTO(next, List.of())));

    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 10L, previous.getPayTime()));
  }

  @Test
  void shouldUseCompanyScopeWhenInsertDoesNotPopulateTenantOnTheOrder() {
    var order = order();
    order.setTenantId(null);
    TenantScope.runCompany(
        8L,
        () ->
            TestTransactions.template()
                .executeWithoutResult(
                    status -> writer.save(new OrderPayloadDTO(order, List.of()))));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(8L, 10L, null));
  }

  @Test
  void shouldReconcilePreIncomeOnlyForChangedAmountsAndClearItAtPayment() {
    Instant placedAt = Instant.parse("2026-11-22T01:00:00Z");
    Instant paidAt = placedAt.plusSeconds(120);
    var previous = order();
    previous.setOrderStatus("UNPAID");
    var unpaid = order();
    unpaid.setOrderTime(placedAt);
    unpaid.setOrderStatus("UNPAID");
    unpaid.setTotalAmount(new BigDecimal("100.00"));
    var repriced = order();
    repriced.setOrderStatus("UNPAID");
    repriced.setTotalAmount(new BigDecimal("80.00"));
    repriced.setSourceUpdateTime(placedAt.plusSeconds(60));
    var paid = order();
    paid.setOrderStatus("PAID");
    paid.setPayTime(paidAt);
    when(orders.selectOne(any())).thenReturn(null, previous, previous, previous);
    when(orders.recordedPreIncome(10L))
        .thenReturn(
            BigDecimal.ZERO,
            new BigDecimal("100.00"),
            new BigDecimal("80.00"),
            new BigDecimal("80.00"));

    TestTransactions.template()
        .executeWithoutResult(
            status -> {
              writer.save(new OrderPayloadDTO(unpaid, List.of()));
              writer.save(new OrderPayloadDTO(repriced, List.of()));
              writer.save(new OrderPayloadDTO(repriced, List.of()));
              writer.save(new OrderPayloadDTO(paid, List.of()));
            });

    verify(orders).appendReceivableEvent(10L, "PRE_INCOME", new BigDecimal("100.00"), placedAt);
    verify(orders)
        .appendReceivableEvent(
            10L, "PRE_INCOME_CHANGE", new BigDecimal("-20.00"), repriced.getSourceUpdateTime());
    verify(orders).appendReceivableEvent(10L, "PRE_INCOME_PAID", new BigDecimal("-80.00"), paidAt);
  }

  @BeforeAll
  static void metadata() {
    for (var type : List.of(OrderDO.class, OrderItemDO.class, RefundDO.class)) {
      TableInfoHelper.initTableInfo(
          new MapperBuilderAssistant(new MybatisConfiguration(), ""), type);
    }
  }

  private static OrderDO order() {
    var o = new OrderDO();
    o.setId(10L);
    o.setTenantId(1L);
    o.setShopId(5L);
    o.setWeidianOrderId("100");
    return o;
  }

  private static OrderItemDO item(long id, String sub, String sku) {
    var i = new OrderItemDO();
    i.setId(id);
    i.setOrderId(10L);
    i.setSubOrderId(sub);
    i.setWeidianItemId("90");
    i.setSkuId(sku);
    i.setAttributionType(0);
    return i;
  }

  private static RefundDetailResponse refund(String raw) {
    return new RefundDetailResponse(
        Instant.parse("2026-10-16T00:00:00Z"),
        Instant.parse("2026-10-16T01:00:00Z"),
        "800",
        "100",
        new BigDecimal("125"),
        JsonMapper.builder().build().readTree(raw));
  }

  @Test
  void shouldInsertOrderAndLinkNewItems_whenOrderIsNew() {
    var o = order();
    var i = item(20, "sub", "sku");
    when(items.selectList(any())).thenReturn(List.of(), List.of(i));
    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.save(new OrderPayloadDTO(o, List.of(i)));
            });
    verify(orders).insert(o);
    verify(items).insert(i);
    verify(attribution).apply(o, List.of(i), false);
    assertThat(i.getOrderId()).isEqualTo(10L);
  }

  @Test
  void shouldPreserveManualDecisionAndSettlement_whenExistingOrderChanges() {
    var existing = order();
    existing.setSettledTime(Instant.parse("2026-10-15T00:00:00Z"));
    var old = item(20, "sub", "old-sku");
    old.setKolId(100L);
    old.setAttributionType(2);
    old.setManualReason("confirmed");
    old.setRefundAmount(new BigDecimal("1.25"));
    var next = order();
    next.setId(null);
    next.setTenantId(null);
    var line = item(99, "sub", "new-sku");
    line.setItemName("Updated product");
    line.setSkuName("Updated size");
    line.setQuantity(2);
    line.setPayAmount(new BigDecimal("9.50"));
    when(orders.selectOne(any())).thenReturn(existing);
    when(items.selectList(any())).thenReturn(List.of(old));

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.save(new OrderPayloadDTO(next, List.of(line)));
            });

    assertThat(next.getId()).isEqualTo(10L);
    assertThat(next.getTenantId()).isEqualTo(1L);
    assertThat(next.getSettledTime()).isEqualTo(existing.getSettledTime());
    assertThat(old.getKolId()).isEqualTo(100L);
    assertThat(old.getAttributionType()).isEqualTo(2);
    assertThat(old.getManualReason()).isEqualTo("confirmed");
    assertThat(old.getRefundAmount()).isEqualByComparingTo("1.25");
    assertThat(old.getSkuId()).isEqualTo("new-sku");
    assertThat(old.getQuantity()).isEqualTo(2);
    assertThat(old.getPayAmount()).isEqualByComparingTo("9.50");
    verify(items, never()).insert(any(OrderItemDO.class));
  }

  @Test
  void shouldKeepStoredUnitPrice_whenIncomingPriceIsMissing() {
    var existing = order();
    existing.setSource(1);
    var old = item(20, "sub", "sku");
    old.setHistoricalUnitPrice(new BigDecimal("5.55"));
    var line = item(99, "sub", "sku");
    line.setQuantity(1);
    line.setPayAmount(new BigDecimal("10.00"));
    when(orders.selectOne(any())).thenReturn(existing);
    when(items.selectList(any())).thenReturn(List.of(old));

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.save(new OrderPayloadDTO(order(), List.of(line)));
            });

    assertThat(old.getHistoricalUnitPrice()).isEqualByComparingTo("5.55");
    verify(items, never()).insert(any(OrderItemDO.class));
  }

  @Test
  void shouldOverwriteStoredUnitPrice_whenIncomingPriceIsPresent() {
    var existing = order();
    existing.setSource(1);
    var old = item(20, "sub", "sku");
    old.setHistoricalUnitPrice(new BigDecimal("5.55"));
    var line = item(99, "sub", "sku");
    line.setQuantity(1);
    line.setPayAmount(new BigDecimal("10.00"));
    line.setHistoricalUnitPrice(new BigDecimal("8.88"));
    when(orders.selectOne(any())).thenReturn(existing);
    when(items.selectList(any())).thenReturn(List.of(old));

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.save(new OrderPayloadDTO(order(), List.of(line)));
            });

    assertThat(old.getHistoricalUnitPrice()).isEqualByComparingTo("8.88");
  }

  @Test
  void shouldKeepImportedUnitPrice_whenApiTakeoverHasNoPrice() {
    var existing = order();
    existing.setSource(2);
    var old = item(20, "sub", "sku");
    old.setHistoricalUnitPrice(new BigDecimal("5.55"));
    var line = item(99, "sub", "sku");
    line.setQuantity(1);
    line.setPayAmount(new BigDecimal("10.00"));
    var next = order();
    next.setId(null);
    next.setTenantId(null);
    next.setSource(1);
    when(orders.selectOne(any())).thenReturn(existing);
    when(items.selectList(any())).thenReturn(List.of(old));

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.save(new OrderPayloadDTO(next, List.of(line)));
            });

    assertThat(old.getHistoricalUnitPrice()).isEqualByComparingTo("5.55");
  }

  @Test
  void shouldFindByShopAndRemoteOrder_whenLookingUpExistingOrder() {
    when(orders.selectOne(any())).thenReturn(order());
    assertThat(writer.find(5, "100").getId()).isEqualTo(10L);
  }

  @Test
  void shouldRejectRefund_whenOrderIsMissing() {
    assertThatThrownBy(() -> writer.saveRefund(5, refund("{}")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Refund order is missing");
    verify(refunds, never()).insert(any(RefundDO.class));
  }

  @Test
  void shouldRejectRefundIdentityChange_whenExistingRefundBelongsToAnotherOrder() {
    when(orders.selectOne(any())).thenReturn(order());
    var existing = new RefundDO();
    existing.setOrderId(99L);
    when(refunds.selectOne(any())).thenReturn(existing);
    assertThatThrownBy(() -> writer.saveRefund(5, refund("{}")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Refund identity conflict");
    verify(refunds, never()).updateById(any(RefundDO.class));
  }

  @Test
  void shouldConvertFenAndSumLinkedCompletedRefunds_whenSubOrderMatches() {
    var o = order();
    var i = item(20, "sub", "s");
    when(orders.selectOne(any())).thenReturn(o);
    when(items.selectList(any())).thenReturn(List.of(i));
    var first = new RefundDO();
    first.setOrderItemId(20L);
    first.setAmount(new BigDecimal("1.25"));
    var second = new RefundDO();
    second.setOrderItemId(20L);
    second.setAmount(new BigDecimal("0.75"));
    var unlinked = new RefundDO();
    unlinked.setAmount(new BigDecimal("10.00"));
    when(refunds.selectList(any())).thenReturn(List.of(first, second, unlinked));

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.saveRefund(
                  5,
                  refund(
                      "{\"refundBasicInfo\":{\"status\":10,\"itemList\":[{\"orderDescId\":\"sub\"}]}}"));
            });

    var saved = ArgumentCaptor.forClass(RefundDO.class);
    verify(refunds).insert(saved.capture());
    assertThat(saved.getValue().getAmount()).isEqualByComparingTo("1.25"); // 125 分 / 100
    assertThat(saved.getValue().getOrderItemId()).isEqualTo(20L);
    assertThat(saved.getValue().getRawStatus()).isEqualTo("10");
    assertThat(i.getRefundAmount()).isEqualByComparingTo("2.00"); // 1.25 + 0.75，排除未关联的 10
    assertThat(o.getLastSyncTime()).isNotNull();
    verify(attribution, never()).apply(any(), any(), eq(false));
  }

  @Test
  void shouldMapRefundDictionaries_whenSavingWeidianRefund() {
    when(orders.selectOne(any())).thenReturn(order());
    when(items.selectList(any())).thenReturn(List.of(item(20, "sub", "s")));
    when(refunds.selectList(any())).thenReturn(List.of());

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.saveRefund(
                  5,
                  refund(
                      "{\"refundBasicInfo\":{\"status\":10,\"refund_type\":\"2\","
                          + "\"itemList\":[{\"orderDescId\":\"sub\"}]}}"));
            });

    var saved = ArgumentCaptor.forClass(RefundDO.class);
    verify(refunds).insert(saved.capture());
    assertThat(saved.getValue().getRefundStatus()).isEqualTo("SUCCESS");
    assertThat(saved.getValue().getRefundType()).isEqualTo("RETURN_REFUND");
  }

  @Test
  void shouldMarkUnrecognizedRefundFieldsAsUnknown_whenSavingWeidianRefund() {
    when(orders.selectOne(any())).thenReturn(order());
    when(items.selectList(any())).thenReturn(List.of());
    when(refunds.selectList(any())).thenReturn(List.of());

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.saveRefund(5, refund("{\"refundBasicInfo\":{\"status\":\"weird\"}}"));
            });

    var saved = ArgumentCaptor.forClass(RefundDO.class);
    verify(refunds).insert(saved.capture());
    assertThat(saved.getValue().getRefundStatus()).isEqualTo("UNKNOWN");
    assertThat(saved.getValue().getRefundType()).isEqualTo("UNKNOWN");
    assertThat(saved.getValue().getRawStatus()).isEqualTo("weird");
  }

  @Test
  void shouldFixImportedRefundToSuccess_whenSavingExcelRefund() {
    when(orders.selectOne(any())).thenReturn(order());
    when(items.selectList(any())).thenReturn(List.of(), List.of());
    when(refunds.selectList(any())).thenReturn(List.of());
    var row = new RefundDO();

    Boolean saved =
        TestTransactions.template()
            .execute(txStatus -> writer.saveImportedRefund(5, "100", "sub", row));
    assertThat(saved).isTrue();

    assertThat(row.getRefundStatus()).isEqualTo("SUCCESS");
    assertThat(row.getRefundType()).isEqualTo("UNKNOWN");
  }

  @Test
  void shouldUseUniqueCurrentShopSku_whenRefundHasNoMatchingSubOrder() {
    when(orders.selectOne(any())).thenReturn(order());
    var first = item(20, "first", "a");
    var second = item(21, "second", "b");
    when(items.selectList(any())).thenReturn(List.of(first, second));
    when(refunds.selectList(any())).thenReturn(List.of());
    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.saveRefund(
                  5,
                  refund(
                      "{\"refundBasicInfo\":{\"status\":10,\"itemList\":[{\"curShopItemId\":\"90\",\"curShopSkuId\":\"b\"}]}}"));
            });
    var saved = ArgumentCaptor.forClass(RefundDO.class);
    verify(refunds).insert(saved.capture());
    assertThat(saved.getValue().getOrderItemId()).isEqualTo(21L);
  }

  @Test
  void shouldClearLinkAndTotals_whenRefundUpdateCannotIdentifyOneItem() {
    when(orders.selectOne(any())).thenReturn(order());
    var existing = new RefundDO();
    existing.setId(30L);
    existing.setOrderId(10L);
    existing.setOrderItemId(20L);
    when(refunds.selectOne(any())).thenReturn(existing);
    var first = item(20, "first", "a");
    var second = item(21, "second", "b");
    when(items.selectList(any())).thenReturn(List.of(first, second));
    when(refunds.selectList(any())).thenReturn(List.of());
    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.saveRefund(
                  5,
                  refund(
                      "{\"refundBasicInfo\":{\"status\":9,\"itemList\":[{\"itemId\":\"90\"}]}}"));
            });
    verify(refunds).updateById(existing);
    assertThat(existing.getOrderItemId()).isNull();
    assertThat(existing.getRawStatus()).isEqualTo("9");
    assertThat(existing.getRefundStatus()).isEqualTo("CLOSED");
    assertThat(OrderCommissionSync.isUnconcludedRefund(existing)).isFalse();
    assertThat(OrderRefundStatuses.of(List.of(existing), null)).isEqualTo("NONE");
    assertThat(first.getRefundAmount()).isEqualByComparingTo("0");
    assertThat(second.getRefundAmount()).isEqualByComparingTo("0");
  }

  @Test
  void shouldKeepRefundAtOrderLevel_whenMultipleOrNoItemsAreProvided() {
    when(orders.selectOne(any())).thenReturn(order());
    when(items.selectList(any())).thenReturn(List.of(item(20, "sub", "s")));
    when(refunds.selectList(any())).thenReturn(List.of());
    for (String raw :
        List.of(
            "{\"refundBasicInfo\":{\"status\":10}}",
            "{\"refundBasicInfo\":{\"status\":10,\"itemList\":[]}}",
            "{\"refundBasicInfo\":{\"status\":10,\"itemList\":[{},{}]}}")) {
      TestTransactions.template()
          .executeWithoutResult(
              txStatus -> {
                writer.saveRefund(5, refund(raw));
              });
    }
    var saved = ArgumentCaptor.forClass(RefundDO.class);
    verify(refunds, org.mockito.Mockito.times(3)).insert(saved.capture());
    assertThat(saved.getAllValues()).allSatisfy(f -> assertThat(f.getOrderItemId()).isNull());
  }

  @Test
  void shouldInsertImportedRefund_andRefreshItemTotals() {
    var existing = order();
    when(orders.selectOne(any())).thenReturn(existing);
    var line = item(20, "sub", "sku");
    line.setRefundAmount(BigDecimal.ZERO);
    when(items.selectList(any())).thenReturn(List.of(line), List.of(line));
    when(refunds.selectList(any()))
        .thenAnswer(
            inv -> {
              var saved = new RefundDO();
              saved.setOrderItemId(20L);
              saved.setAmount(new BigDecimal("1.25"));
              saved.setRawStatus("10");
              return List.of(saved);
            });
    var row = new RefundDO();
    row.setWeidianRefundNo("R-IMP");
    row.setAmount(new BigDecimal("1.25"));
    row.setRefundTime(Instant.parse("2026-10-16T01:00:00Z"));
    row.setFinishTime(Instant.parse("2026-10-16T02:00:00Z"));
    Boolean savedAgain =
        TestTransactions.template()
            .execute(txStatus -> writer.saveImportedRefund(5L, "100", "sub", row));
    assertThat(savedAgain).isTrue();
    assertThat(row.getRawStatus()).isEqualTo("10");
    assertThat(row.getOrderId()).isEqualTo(10L);
    assertThat(row.getOrderItemId()).isEqualTo(20L);
    verify(refunds).insert(row);
    assertThat(line.getRefundAmount()).isEqualByComparingTo("1.25");
  }

  @Test
  void shouldReturnFalse_whenImportedRefundOrderMissing() {
    when(orders.selectOne(any())).thenReturn(null);
    assertThat(writer.saveImportedRefund(5L, "missing", "", new RefundDO())).isFalse();
    verify(refunds, never()).insert(any(RefundDO.class));
  }

  @Test
  void shouldDeleteImportOnlyLines_whenApiSyncReplacesSource2() {
    var existing = order();
    existing.setSource(2);
    var importLine = item(20, "line-imported", "old");
    importLine.setPayAmount(new BigDecimal("10.00"));
    var apiLine = item(99, "wd-sub-1", "sku");
    apiLine.setWeidianItemId("90");
    apiLine.setItemName("API item");
    apiLine.setSkuName("");
    apiLine.setQuantity(1);
    apiLine.setPayAmount(new BigDecimal("10.00"));
    apiLine.setRefundAmount(BigDecimal.ZERO);
    var next = order();
    next.setId(null);
    next.setTenantId(null);
    next.setSource(1);
    next.setPayAmount(new BigDecimal("10.00"));
    when(orders.selectOne(any())).thenReturn(existing);
    // previous items, then remaining after delete
    when(items.selectList(any())).thenReturn(List.of(importLine), List.of(apiLine));
    var linkedRefund = new RefundDO();
    linkedRefund.setId(70L);
    linkedRefund.setOrderItemId(20L);
    when(refunds.selectList(any())).thenReturn(List.of(linkedRefund));

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.save(new OrderPayloadDTO(next, List.of(apiLine)));
            });

    verify(items).insert(apiLine);
    verify(items).deleteById(20L);
    assertThat(linkedRefund.getOrderItemId()).isNull();
    verify(refunds).updateById(linkedRefund);
    verify(attribution).apply(eq(next), eq(List.of(apiLine)), eq(false));
  }

  @Test
  void shouldKeepImportLines_whenSavingAnotherImportSource2() {
    var existing = order();
    existing.setSource(2);
    var old = item(20, "line-a", "sku");
    var nextLine = item(99, "line-b", "sku");
    nextLine.setWeidianItemId("91");
    nextLine.setItemName("B");
    nextLine.setSkuName("");
    nextLine.setQuantity(1);
    nextLine.setPayAmount(new BigDecimal("5.00"));
    nextLine.setRefundAmount(BigDecimal.ZERO);
    var next = order();
    next.setId(null);
    next.setSource(2);
    when(orders.selectOne(any())).thenReturn(existing);
    when(items.selectList(any())).thenReturn(List.of(old), List.of(old, nextLine));

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> {
              writer.save(new OrderPayloadDTO(next, List.of(nextLine)));
            });

    verify(items).insert(nextLine);
    verify(items, never()).deleteById(anyLong());
  }

  // --- Split-family write path (task 187) ---

  private static OrderDO splitParent() {
    var p = order();
    p.setAttributionStatus("SPLIT");
    p.setOrderTime(Instant.parse("2026-11-02T09:00:00Z"));
    p.setPayTime(Instant.parse("2026-11-02T10:00:00Z"));
    p.setOrderStatus("PAID");
    p.setRawStatus("PAID");
    p.setSource(1);
    p.setPayAmount(new BigDecimal("100.00"));
    p.setTotalAmount(new BigDecimal("105.00"));
    p.setFreight(new BigDecimal("5.00"));
    p.setDiscount(BigDecimal.ZERO.setScale(2));
    return p;
  }

  private static OrderDO child(long id, int seq, Long kolId, String status) {
    var c = new OrderDO();
    c.setId(id);
    c.setTenantId(1L);
    c.setShopId(5L);
    c.setParentOrderId(10L);
    c.setSourceWeidianOrderId("100");
    c.setSplitSeq(seq);
    c.setWeidianOrderId("100-" + seq);
    c.setKolId(kolId);
    c.setAttributionStatus(status);
    c.setSource(1);
    return c;
  }

  private static OrderItemDO splitLine(long id, long orderId, String sub, String pay, Long kolId) {
    var i = new OrderItemDO();
    i.setId(id);
    i.setOrderId(orderId);
    i.setSubOrderId(sub);
    i.setWeidianItemId("90");
    i.setSkuId("sku");
    i.setQuantity(1);
    i.setPayAmount(new BigDecimal(pay));
    i.setRefundAmount(BigDecimal.ZERO.setScale(2));
    i.setAttributionType(kolId == null ? 0 : 1);
    i.setKolId(kolId);
    return i;
  }

  private void stubFamily(OrderDO parent, List<OrderDO> children, List<OrderItemDO> allItems) {
    when(family.isSplitParent(parent)).thenReturn(true);
    when(family.childrenOf(10L)).thenReturn(children);
    when(family.allItems(any(OrderDO.class))).thenReturn(allItems);
    for (OrderDO childOrder : children) {
      List<OrderItemDO> own =
          allItems.stream().filter(i -> i.getOrderId().equals(childOrder.getId())).toList();
      when(family.itemsOf(childOrder.getId())).thenReturn(own);
    }
  }

  @Test
  void shouldUpdateSplitFamilyAndReallocate_whenSubsequentSyncArrives() {
    var parent = splitParent();
    var childA = child(20L, 1, 11L, "ATTRIBUTED");
    var childB = child(21L, 2, 12L, "ATTRIBUTED");
    var lineA = splitLine(30L, 20L, "sa", "70.00", 11L);
    var lineB = splitLine(31L, 21L, "sb", "30.00", 12L);
    stubFamily(parent, List.of(childA, childB), List.of(lineA, lineB));
    when(orders.selectOne(any())).thenReturn(parent);
    when(orders.maxSplitSeq(10L)).thenReturn(2);
    when(tenantResolver.currentLoginTenantId()).thenReturn(null);
    var next = splitParent();
    next.setId(null);
    next.setTenantId(null);
    var payloadA = splitLine(0L, 0L, "sa", "75.00", null);
    var payloadB = splitLine(0L, 0L, "sb", "30.00", null);

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> splitWriter.save(new OrderPayloadDTO(next, List.of(payloadA, payloadB))));

    // Parent stays the hidden anchor and gets the synced head.
    assertThat(next.getId()).isEqualTo(10L);
    assertThat(next.getTenantId()).isEqualTo(1L);
    assertThat(next.getAttributionStatus()).isEqualTo("SPLIT");
    assertThat(next.getKolId()).isNull();
    assertThat(next.getBdUserId()).isNull();
    assertThat(next.getParentOrderId()).isNull();
    // Existing lines keep their child and attribution; only sync fields change.
    assertThat(lineA.getOrderId()).isEqualTo(20L);
    assertThat(lineA.getPayAmount()).isEqualByComparingTo("75.00");
    assertThat(lineA.getKolId()).isEqualTo(11L);
    assertThat(lineB.getOrderId()).isEqualTo(21L);
    verify(items, never()).insert(any(OrderItemDO.class));
    // Re-allocated child amounts still sum up to the parent amounts.
    assertThat(childA.getPayAmount()).isEqualByComparingTo("71.43");
    assertThat(childB.getPayAmount()).isEqualByComparingTo("28.57");
    assertThat(childA.getPayAmount().add(childB.getPayAmount())).isEqualByComparingTo("100.00");
    assertThat(childA.getTotalAmount()).isEqualByComparingTo("75.00");
    assertThat(childB.getTotalAmount()).isEqualByComparingTo("30.00");
    assertThat(childA.getFreight().add(childB.getFreight())).isEqualByComparingTo("5.00");
    assertThat(childA.getCommissionBasisReason()).isEqualTo(parent.getCommissionBasisReason());
    // Commission runs per child (task 188 moves this to one family sync).
    verify(splitSync).sync(same(childA), eq(List.of(lineA)));
    verify(splitSync).sync(same(childB), eq(List.of(lineB)));
    verify(splitSync, never()).sync(same(parent), any());
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 10L, null));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 20L, null));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 21L, null));
    verify(attribution, never()).apply(any(), any(), eq(false));
  }

  @Test
  void shouldPlaceNewMappedLineIntoExistingCreatorChild() {
    var parent = splitParent();
    var childA = child(20L, 1, 11L, "ATTRIBUTED");
    var lineA = splitLine(30L, 20L, "sa", "70.00", 11L);
    var newLine = splitLine(0L, 0L, "sc", "30.00", null);
    when(family.isSplitParent(parent)).thenReturn(true);
    when(family.childrenOf(10L)).thenReturn(List.of(childA));
    // First allItems call feeds line distribution, the second one the re-allocation.
    when(family.allItems(any(OrderDO.class))).thenReturn(List.of(lineA), List.of(lineA, newLine));
    when(family.itemsOf(20L)).thenReturn(List.of(lineA, newLine));
    when(orders.selectOne(any())).thenReturn(parent);
    when(orders.maxSplitSeq(10L)).thenReturn(1);
    when(tenantResolver.currentLoginTenantId()).thenReturn(null);
    when(mappings.findAt(5L, "90", parent.getPayTime()))
        .thenReturn(List.of(new KolItemRefDTO(9L, 11L, 3L, 1L)));
    var next = splitParent();
    next.setId(null);

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> splitWriter.save(new OrderPayloadDTO(next, List.of(newLine))));

    assertThat(newLine.getOrderId()).isEqualTo(20L);
    assertThat(newLine.getKolId()).isEqualTo(11L);
    assertThat(newLine.getAttributionType()).isEqualTo(1);
    assertThat(childA.getPayAmount()).isEqualByComparingTo("100.00");
    verify(orders, never()).insert(any(OrderDO.class));
    verify(splitSync).sync(same(childA), eq(List.of(lineA, newLine)));
  }

  @Test
  void shouldCreateChildForNewCreator_whenMappedLineHasNoChild() {
    var parent = splitParent();
    var childA = child(20L, 1, 11L, "ATTRIBUTED");
    var lineA = splitLine(30L, 20L, "sa", "70.00", 11L);
    var newLine = splitLine(0L, 0L, "sc", "30.00", null);
    when(family.isSplitParent(parent)).thenReturn(true);
    when(family.childrenOf(10L)).thenReturn(List.of(childA));
    when(family.allItems(any(OrderDO.class))).thenReturn(List.of(lineA), List.of(lineA, newLine));
    when(family.itemsOf(20L)).thenReturn(List.of(lineA));
    when(family.itemsOf(22L)).thenReturn(List.of(newLine));
    when(orders.selectOne(any())).thenReturn(parent);
    when(orders.maxSplitSeq(10L)).thenReturn(2);
    when(tenantResolver.currentLoginTenantId()).thenReturn(null);
    when(ownership.bdAt(13L, parent.getPayTime())).thenReturn(55L);
    when(orders.insert(any(OrderDO.class)))
        .thenAnswer(
            invocation -> {
              invocation.getArgument(0, OrderDO.class).setId(22L);
              return 1;
            });
    when(mappings.findAt(5L, "90", parent.getPayTime()))
        .thenReturn(List.of(new KolItemRefDTO(9L, 13L, 3L, 1L)));
    var next = splitParent();
    next.setId(null);

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> splitWriter.save(new OrderPayloadDTO(next, List.of(newLine))));

    ArgumentCaptor<OrderDO> inserted = ArgumentCaptor.forClass(OrderDO.class);
    verify(orders).insert(inserted.capture());
    var created = inserted.getValue();
    assertThat(created.getWeidianOrderId()).isEqualTo("100-3");
    assertThat(created.getSplitSeq()).isEqualTo(3);
    assertThat(created.getKolId()).isEqualTo(13L);
    assertThat(created.getBdUserId()).isEqualTo(55L);
    assertThat(created.getAttributionStatus()).isEqualTo("ATTRIBUTED");
    assertThat(created.getOrderStatus()).isEqualTo("PAID");
    assertThat(newLine.getOrderId()).isEqualTo(22L);
    assertThat(newLine.getAttributionType()).isEqualTo(1);
    assertThat(created.getPayAmount()).isEqualByComparingTo("30.00");
    assertThat(childA.getPayAmount()).isEqualByComparingTo("70.00");
    verify(splitSync).sync(same(created), eq(List.of(newLine)));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 22L, null));
  }

  @Test
  void shouldPutUnmappedNewLineIntoUnmatchedChild() {
    var parent = splitParent();
    var childA = child(20L, 1, 11L, "ATTRIBUTED");
    var lineA = splitLine(30L, 20L, "sa", "70.00", 11L);
    var newLine = splitLine(0L, 0L, "sc", "30.00", null);
    when(family.isSplitParent(parent)).thenReturn(true);
    when(family.childrenOf(10L)).thenReturn(List.of(childA));
    when(family.allItems(any(OrderDO.class))).thenReturn(List.of(lineA), List.of(lineA, newLine));
    when(family.itemsOf(20L)).thenReturn(List.of(lineA));
    when(family.itemsOf(22L)).thenReturn(List.of(newLine));
    when(orders.selectOne(any())).thenReturn(parent);
    when(orders.maxSplitSeq(10L)).thenReturn(2);
    when(tenantResolver.currentLoginTenantId()).thenReturn(null);
    when(orders.insert(any(OrderDO.class)))
        .thenAnswer(
            invocation -> {
              invocation.getArgument(0, OrderDO.class).setId(22L);
              return 1;
            });
    when(mappings.findAt(5L, "90", parent.getPayTime())).thenReturn(List.of());
    var next = splitParent();
    next.setId(null);

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> splitWriter.save(new OrderPayloadDTO(next, List.of(newLine))));

    ArgumentCaptor<OrderDO> inserted = ArgumentCaptor.forClass(OrderDO.class);
    verify(orders).insert(inserted.capture());
    var unmatched = inserted.getValue();
    assertThat(unmatched.getKolId()).isNull();
    assertThat(unmatched.getBdUserId()).isNull();
    assertThat(unmatched.getAttributionStatus()).isEqualTo("UNMATCHED");
    assertThat(unmatched.getWeidianOrderId()).isEqualTo("100-3");
    assertThat(newLine.getOrderId()).isEqualTo(22L);
    assertThat(newLine.getKolId()).isNull();
    assertThat(newLine.getAttributionType()).isZero();
    assertThat(unmatched.getPayAmount()).isEqualByComparingTo("30.00");
  }

  @Test
  void shouldDeleteVanishedLinesAndEmptyChildren_whenApiSyncShrinksFamily() {
    var parent = splitParent();
    var childA = child(20L, 1, 11L, "ATTRIBUTED");
    var lineB = splitLine(31L, 20L, "sb", "30.00", 11L);
    var newLine = splitLine(0L, 0L, "sa", "100.00", null);
    when(family.isSplitParent(parent)).thenReturn(true);
    when(family.childrenOf(10L)).thenReturn(List.of(childA));
    // First allItems call feeds line distribution, the second one the re-allocation.
    when(family.allItems(any(OrderDO.class))).thenReturn(List.of(lineB), List.of(newLine));
    when(family.itemsOf(20L)).thenReturn(List.of()); // emptied by the vanished line
    when(family.itemsOf(22L)).thenReturn(List.of(newLine));
    when(orders.selectOne(any())).thenReturn(parent);
    when(orders.maxSplitSeq(10L)).thenReturn(1);
    when(tenantResolver.currentLoginTenantId()).thenReturn(null);
    when(orders.insert(any(OrderDO.class)))
        .thenAnswer(
            invocation -> {
              invocation.getArgument(0, OrderDO.class).setId(22L);
              return 1;
            });
    when(mappings.findAt(5L, "90", parent.getPayTime())).thenReturn(List.of());
    // Detach of the vanished line, then refund migration of the emptied child.
    var orphaned = new RefundDO();
    when(refunds.selectList(any())).thenReturn(List.of(), List.of(orphaned));
    var next = splitParent();
    next.setId(null);

    TestTransactions.template()
        .executeWithoutResult(
            txStatus -> splitWriter.save(new OrderPayloadDTO(next, List.of(newLine))));

    verify(items).deleteById(31L);
    // The emptied child is logically deleted and its refund stays under the parent.
    verify(orders).deleteById(20L);
    assertThat(orphaned.getOrderId()).isEqualTo(10L);
    assertThat(orphaned.getOrderItemId()).isNull();
    assertThat(newLine.getOrderId()).isEqualTo(22L);
    ArgumentCaptor<OrderDO> inserted = ArgumentCaptor.forClass(OrderDO.class);
    verify(orders).insert(inserted.capture());
    assertThat(inserted.getValue().getAttributionStatus()).isEqualTo("UNMATCHED");
    assertThat(inserted.getValue().getPayAmount()).isEqualByComparingTo("100.00");
  }

  @Test
  void shouldRouteRefundToChildLine_whenSplitFamilyMatchesUniquely() {
    var parent = splitParent();
    var childA = child(20L, 1, 11L, "ATTRIBUTED");
    var childB = child(21L, 2, 12L, "ATTRIBUTED");
    var lineA = splitLine(30L, 20L, "sa", "70.00", 11L);
    var lineB = splitLine(31L, 21L, "sb", "30.00", 12L);
    when(family.isSplitParent(parent)).thenReturn(true);
    when(family.childrenOf(10L)).thenReturn(List.of(childA, childB));
    when(family.allItems(any(OrderDO.class))).thenReturn(List.of(lineA, lineB));
    when(orders.selectOne(any())).thenReturn(parent);
    // refreshRefundState walks parent, childA, childB in order.
    when(items.selectList(any())).thenReturn(List.of(), List.of(lineA), List.of(lineB));
    when(refunds.selectList(any())).thenReturn(List.of());
    when(tenantResolver.currentLoginTenantId()).thenReturn(null);

    TestTransactions.template()
        .executeWithoutResult(
            txStatus ->
                splitWriter.saveRefund(
                    5,
                    refund(
                        "{\"refundBasicInfo\":{\"status\":10,\"itemList\":[{\"orderDescId\":\"sa\"}]}}")));

    var saved = ArgumentCaptor.forClass(RefundDO.class);
    verify(refunds).insert(saved.capture());
    assertThat(saved.getValue().getOrderId()).isEqualTo(20L);
    assertThat(saved.getValue().getOrderItemId()).isEqualTo(30L);
    assertThat(lineA.getRefundAmount()).isEqualByComparingTo("0");
    verify(splitSync).sync(same(childA), eq(List.of(lineA)));
    verify(splitSync).sync(same(childB), eq(List.of(lineB)));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 10L, null));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 20L, null));
    verify(events).publishEvent(new OrderStatsDateChangedEvent(1L, 21L, null));
  }

  @Test
  void shouldKeepRefundOnParent_whenSplitFamilyHasNoUniqueMatch() {
    var parent = splitParent();
    var childA = child(20L, 1, 11L, "ATTRIBUTED");
    var lineA = splitLine(30L, 20L, "sa", "70.00", 11L);
    var lineB = splitLine(31L, 20L, "sa", "30.00", 11L);
    when(family.isSplitParent(parent)).thenReturn(true);
    when(family.childrenOf(10L)).thenReturn(List.of(childA));
    when(family.allItems(any(OrderDO.class))).thenReturn(List.of(lineA, lineB));
    when(orders.selectOne(any())).thenReturn(parent);
    when(items.selectList(any())).thenReturn(List.of());
    when(refunds.selectList(any())).thenReturn(List.of());
    when(tenantResolver.currentLoginTenantId()).thenReturn(null);

    TestTransactions.template()
        .executeWithoutResult(
            txStatus ->
                splitWriter.saveRefund(
                    5,
                    refund(
                        "{\"refundBasicInfo\":{\"status\":10,\"itemList\":[{\"orderDescId\":\"sa\"}]}}")));

    var saved = ArgumentCaptor.forClass(RefundDO.class);
    verify(refunds).insert(saved.capture());
    assertThat(saved.getValue().getOrderId()).isEqualTo(10L);
    assertThat(saved.getValue().getOrderItemId()).isNull();
    verify(splitSync).sync(same(parent), eq(List.of()));
    verify(splitSync).sync(same(childA), eq(List.of()));
  }

  @Test
  void shouldAllowRefundReroutingWithinSplitFamily() {
    var parent = splitParent();
    var childA = child(20L, 1, 11L, "ATTRIBUTED");
    var lineA = splitLine(30L, 20L, "sa", "70.00", 11L);
    when(family.isSplitParent(parent)).thenReturn(true);
    when(family.childrenOf(10L)).thenReturn(List.of(childA));
    when(family.allItems(any(OrderDO.class))).thenReturn(List.of(lineA));
    when(orders.selectOne(any())).thenReturn(parent);
    when(items.selectList(any())).thenReturn(List.of(lineA));
    var existing = new RefundDO();
    existing.setId(40L);
    existing.setOrderId(10L);
    existing.setFinishTime(Instant.parse("2026-11-03T00:00:00Z"));
    when(refunds.selectOne(any())).thenReturn(existing);
    when(refunds.selectList(any())).thenReturn(List.of());
    when(tenantResolver.currentLoginTenantId()).thenReturn(null);

    TestTransactions.template()
        .executeWithoutResult(
            txStatus ->
                splitWriter.saveRefund(
                    5,
                    refund(
                        "{\"refundBasicInfo\":{\"status\":10,\"itemList\":[{\"orderDescId\":\"sa\"}]}}")));

    assertThat(existing.getOrderId()).isEqualTo(20L);
    assertThat(existing.getOrderItemId()).isEqualTo(30L);
    verify(refunds).updateById(existing);
  }
}
