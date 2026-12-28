package com.tcrm.admin.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.tcrm.admin.PostgresTestMigrations;
import com.tcrm.admin.kol.mapper.KolMapper;
import com.tcrm.admin.order.api.OrderEvidenceApi.DetailSort;
import com.tcrm.admin.order.api.OrderEvidenceApi.EvidenceRow;
import com.tcrm.admin.order.api.OrderEvidenceApi.Kind;
import com.tcrm.admin.order.api.OrderEvidenceApi.ProductBreakdown;
import com.tcrm.admin.order.api.OrderEvidenceApi.Selection;
import com.tcrm.admin.order.api.OrderStatsApi.RankDimension;
import com.tcrm.admin.order.api.OrderStatsApi.ScopeDTO;
import com.tcrm.admin.order.mapper.OrderDailyStatsMapper;
import com.tcrm.admin.order.mapper.OrderEvidenceMapper;
import com.tcrm.admin.order.mapper.OrderSettlementFlowMapper;
import com.tcrm.admin.order.mapper.OrderStatsMapper;
import com.tcrm.admin.order.service.OrderStatsService;
import com.tcrm.admin.stats.mapper.StatsRollupMapper;
import com.tcrm.admin.stats.service.StatsRollupService;
import com.tcrm.admin.system.mapper.SysUserTenantMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.scripting.defaults.DefaultParameterHandler;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Tag("docker")
@Testcontainers
class OrderStatsIT {
  private static final Logger LOG = LoggerFactory.getLogger(OrderStatsIT.class);

  @Container
  static final PostgreSQLContainer PG =
      new PostgreSQLContainer("postgres:17.11").withPassword(UUID.randomUUID().toString());

  private static final Instant FROM = Instant.parse("2026-11-02T16:00:00Z");
  private static final Instant UNTIL = Instant.parse("2026-11-03T16:00:00Z");

  @Test
  void aggregatesCrossPeriodRefundsAndIsolatesTenantAndBusinessOwner() {
    var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    PostgresTestMigrations.configure().dataSource(source).load().migrate();
    var jdbc = new JdbcTemplate(source);
    jdbc.execute(
        """
        INSERT INTO crm_order (
          id, tenant_id, shop_id, weidian_order_id, bd_user_id, kol_id, settled_time,
          attribution_status, order_status, raw_status, order_time, pay_time, total_amount,
          pay_amount, freight, discount, source, last_sync_time, create_time, update_time
        )
        SELECT id, tenant, 1, 't144-' || id, owner, 11, NULL,
               'ATTRIBUTED', 'PAID', '1', '2026-11-01T00:00:00Z', paid::timestamptz,
               amount, amount, 0, 0, 1, now(), now(), now()
        FROM (VALUES
          (1, 4, 9, '2026-11-02T16:00:00Z', 100),
          (2, 4, 9, '2026-11-02T15:59:59Z', 80),
          (3, 4, 10, '2026-11-03T00:00:00Z', 200),
          (4, 5, 9, '2026-11-03T00:00:00Z', 300),
          (5, 4, 9, '2026-11-03T16:00:00Z', 400),
          (6, 4, NULL, '2026-11-03T00:00:00Z', 50)
        ) fixture(id, tenant, owner, paid, amount)
        """);
    jdbc.execute(
        """
        INSERT INTO crm_order_item (
          id, tenant_id, order_id, sub_order_id, weidian_item_id, sku_id, item_name, sku_name,
          quantity, pay_amount, refund_amount, attribution_type, create_time, update_time
        )
        VALUES
          (1, 4, 1, 't144-a', 'A', '1', 'A', '1', 2, 60, 0, 1, now(), now()),
          (2, 4, 1, 't144-b', 'A', '2', 'A', '2', 1, 40, 0, 1, now(), now()),
          (3, 4, 1, 't144-deleted', 'A', '3', 'A', '3', 20, 0, 0, 1, now(), now())
        """);
    jdbc.update("UPDATE crm_order_item SET is_deleted = TRUE WHERE id = 3");
    jdbc.update("UPDATE crm_order_item SET kol_id = 11, kol_item_id = 101 WHERE tenant_id = 4");
    jdbc.execute(
        """
        INSERT INTO crm_refund (
          id, tenant_id, order_id, weidian_refund_no, amount, raw_status,
          refund_status, refund_time, finish_time, create_time, update_time
        )
        SELECT id, 4, order_id, 't144-r' || id, amount, '10', status,
               '2026-11-01T00:00:00Z', finished::timestamptz, now(), now()
        FROM (VALUES
          (1, 1, 10, 'SUCCESS', '2026-11-03T17:00:00Z'),
          (2, 1, 20, 'SUCCESS', '2026-11-03T18:00:00Z'),
          (3, 2, 15, 'SUCCESS', '2026-11-03T01:00:00Z'),
          (4, 2, 5, 'SUCCESS', '2026-11-03T02:00:00Z'),
          (5, 1, 40, 'PROCESSING', NULL),
          (6, 1, 2, 'SUCCESS', '2026-12-02T15:59:59Z'),
          (7, 1, 8, 'SUCCESS', '2026-12-02T16:00:00Z')
        ) fixture(id, order_id, amount, status, finished)
        """);
    jdbc.update("UPDATE crm_refund SET order_item_id = 1 WHERE order_id = 1");

    jdbc.execute(
        """
        INSERT INTO crm_order_settlement_flow (
          id, tenant_id, shop_id, weidian_order_id, refund_id, trade_sub_type, trade_time,
          amount_raw, amount_cny, query_type, fingerprint, first_pulled_at, last_pulled_at, create_time, update_time
        )
        SELECT id, tenant, shop, CASE WHEN id IN (1, 2) THEN 't144-1' ELSE 't144-flow-' || id END,
               CASE WHEN id = 2 THEN 't144-r1' END, subtype, posted::timestamptz,
               CASE WHEN id = 9 THEN 7500 ELSE amount * 100 END, amount, query_type,
               lpad(id::text, 64, '0'), now(), now(), now(), now()
        FROM (VALUES
          (1, 4, 1, '货款收入', '2026-11-02T16:00:00Z', 100.75, 'INCOME_DETAIL'),
          (2, 4, 1, '退款', '2026-11-03T15:59:59Z', -20.25, 'INCOME_DETAIL'),
          (3, 4, 1, '交易手续费', '2026-11-03T09:00:00Z', -10, 'INCOME_DETAIL'),
          (4, 4, 1, '分润', '2026-11-03T09:00:00Z', -30, 'INCOME_DETAIL'),
          (5, 4, 1, '退款', '2026-11-03T09:00:00Z', -50, 'PRE_SETTLE_REFUND'),
          (6, 4, 1, '货款收入', '2026-11-03T16:00:00Z', 200, 'INCOME_DETAIL'),
          (7, 5, 1, '货款收入', '2026-11-03T09:00:00Z', 300, 'INCOME_DETAIL'),
          (8, 4, 2, '货款收入', '2026-11-03T09:00:00Z', 400, 'INCOME_DETAIL'),
          (9, 4, 3, '货款收入', '2026-11-03T09:00:00Z', NULL, 'INCOME_DETAIL')
        ) fixture(id, tenant, shop, subtype, posted, amount, query_type)
        """);
    jdbc.update("UPDATE crm_order_settlement_flow SET order_id = 1 WHERE id = 1");
    var configuration =
        new Configuration(new Environment("t144", new JdbcTransactionFactory(), source));
    configuration.setMapUnderscoreToCamelCase(true);
    configuration.addMapper(OrderStatsMapper.class);
    configuration.addMapper(OrderSettlementFlowMapper.class);
    configuration.addMapper(OrderDailyStatsMapper.class);
    configuration.addMapper(OrderEvidenceMapper.class);
    configuration.addMapper(KolMapper.class);
    configuration.addMapper(SysUserTenantMapper.class);
    configuration.addMapper(StatsRollupMapper.class);
    configuration.addMapper(com.tcrm.admin.product.mapper.ProductMapper.class);
    var factory = new SqlSessionFactoryBuilder().build(configuration);

    try (var session = factory.openSession()) {
      var mapper = session.getMapper(OrderStatsMapper.class);
      var settlements = session.getMapper(OrderSettlementFlowMapper.class);
      var settlement = settlements.shopReceivables(4, java.util.List.of(1L), FROM, UNTIL);
      assertThat(settlement.increase()).isEqualByComparingTo("100.75");
      assertThat(settlement.decrease()).isEqualByComparingTo("20.25");
      assertThat(settlement.net()).isEqualByComparingTo("80.50");
      assertThat(settlements.countShopReceivables(4, 1, FROM, UNTIL)).isEqualTo(2);
      var flows = settlements.pageShopReceivables(4, 1, FROM, UNTIL, 20, 0);
      assertThat(flows)
          .satisfiesExactly(
              refund -> {
                assertThat(refund.amountType()).isEqualTo("REFUND");
                assertThat(refund.amount()).isEqualByComparingTo("-20.25");
                assertThat(refund.eventTime()).isEqualTo(UNTIL.minusSeconds(1));
                assertThat(refund.product()).isEqualTo("A");
                assertThat(refund.sku()).isEqualTo("1");
                assertThat(refund.spuId()).isNull();
              },
              income -> {
                assertThat(income.amountType()).isEqualTo("INCREASE");
                assertThat(income.amount()).isEqualByComparingTo("100.75");
                assertThat(income.eventTime()).isEqualTo(FROM);
                assertThat(income.itemCount()).isEqualTo(2);
                assertThat(income.product()).isNull();
                assertThat(income.spuId()).isNull();
              });
      jdbc.update("UPDATE crm_order_item SET weidian_item_id = 'B' WHERE id = 2");
      session.clearCache();
      assertThat(settlements.pageShopReceivables(4, 1, FROM, UNTIL, 1, 1))
          .singleElement()
          .satisfies(flow -> assertThat(flow.spuId()).isNull());
      jdbc.update("UPDATE crm_order_item SET weidian_item_id = 'A' WHERE id = 2");
      assertThat(settlements.pageShopReceivables(4, 1, FROM, UNTIL, 1, 1))
          .singleElement()
          .satisfies(flow -> assertThat(flow.id()).isEqualTo(1L));
      assertThat(settlements.shopReceivables(4, java.util.List.of(3L), FROM, UNTIL)).isNull();
      assertThat(settlements.pageShopReceivables(4, 3, FROM, UNTIL, 20, 0))
          .singleElement()
          .satisfies(flow -> assertThat(flow.amount()).isNull());
      assertThat(settlements.shopReceivables(4, java.util.List.of(4L), FROM, UNTIL)).isNull();
      var own = mapper.totals(new ScopeDTO(4, 9L, 1L, 11L, 9L), FROM, UNTIL);
      assertThat(own.paidOrders()).isEqualTo(1);
      assertThat(own.units()).isEqualTo(3);
      assertThat(own.sales()).isEqualByComparingTo("100");
      assertThat(own.cohortRefunds()).isEqualByComparingTo("32");
      assertThat(own.completedRefunds()).isEqualByComparingTo("20");
      assertThat(own.refundedOrders()).isEqualTo(1);
      assertThat(own.updatedAt()).isNotNull();

      var affiliate = new ScopeDTO(4, 9L, null, null, null, null, null, null, null, true);
      jdbc.update("UPDATE crm_order SET pay_amount = 150, freight = 50 WHERE id = 1");
      jdbc.update("UPDATE crm_order_item SET kol_id = NULL WHERE id = 2");
      session.clearCache();
      var affiliateTotals = mapper.totals(affiliate, FROM, UNTIL);
      assertThat(affiliateTotals.paidOrders()).isEqualTo(1);
      assertThat(affiliateTotals.units()).isEqualTo(2);
      assertThat(affiliateTotals.sales()).isEqualByComparingTo("60");
      assertThat(mapper.rankFacts(affiliate, RankDimension.SHOP, FROM, UNTIL))
          .singleElement()
          .satisfies(row -> assertThat(row.sales()).isEqualByComparingTo("60"));
      assertThat(mapper.unsettledCommission(affiliate, FROM, UNTIL)).isNull();
      jdbc.update("UPDATE crm_order SET pay_amount = 100, freight = 0 WHERE id = 1");
      jdbc.update("UPDATE crm_order_item SET kol_id = 11 WHERE id = 2");
      session.clearCache();

      var evidence = session.getMapper(OrderEvidenceMapper.class);
      var scope = new ScopeDTO(4, 9L, 1L, 11L, null, java.util.List.of(1L));
      assertThat(mapper.scopedSettlement(scope, FROM, UNTIL)).isEqualByComparingTo("80.50");
      var inviterScope = new ScopeDTO(4, null, 1L, null, 9L, java.util.List.of(1L));
      assertThat(mapper.scopedSettlement(inviterScope, FROM, UNTIL)).isEqualByComparingTo("80.50");
      var anotherOwner = new ScopeDTO(4, 10L, 1L, 11L, null, java.util.List.of(1L));
      assertThat(mapper.scopedSettlement(anotherOwner, FROM, UNTIL)).isNull();
      var anotherCreator = new ScopeDTO(4, 9L, 1L, 12L, null, java.util.List.of(1L));
      assertThat(mapper.scopedSettlement(anotherCreator, FROM, UNTIL)).isNull();
      var creatorEvidence = new Selection(scope, 11L, null, null, null, FROM, UNTIL);
      var counts = evidence.productOrderCounts(creatorEvidence);
      assertThat(counts.paidOrders()).isEqualTo(1);
      assertThat(counts.refundedOrders()).isEqualTo(1);
      assertThat(evidence.count(creatorEvidence, Kind.ORDERS)).isEqualTo(2);
      assertThat(evidence.count(creatorEvidence, Kind.REFUNDS)).isEqualTo(2);
      var grouped = creatorEvidence.groupedByOrder();
      for (var kind : Kind.values()) {
        assertThat(evidence.count(grouped, kind)).isEqualTo(1);
        assertThat(evidence.page(grouped, kind, 1, 0)).hasSize(2);
        assertThat(evidence.page(grouped, kind, 1, 1)).isEmpty();
      }
      assertThat(
              evidence.pageWithSort(grouped, Kind.REFUNDS, 1, 0, DetailSort.REFUND_AMOUNT, false))
          .allSatisfy(
              row -> {
                assertThat(row.orderNo()).isEqualTo("t144-2");
                assertThat(row.orderPaidAt()).isEqualTo(FROM.minusSeconds(1));
                assertThat(row.eventTime()).isAfter(FROM);
              });
      var shopEvidence = new Selection(scope, null, null, null, null, FROM, UNTIL);
      var productEvidence = new Selection(scope, null, null, "A", null, FROM, UNTIL);
      assertThat(evidence.count(shopEvidence, Kind.ORDERS)).isEqualTo(2);
      assertThat(evidence.page(shopEvidence, Kind.ORDERS, 1, 1))
          .singleElement()
          .satisfies(row -> assertThat(row.units()).isEqualTo(2));
      for (var sort :
          java.util.List.of(
              DetailSort.UNITS,
              DetailSort.SALES_AMOUNT,
              DetailSort.REFUND_AMOUNT,
              DetailSort.NET_SALES_AMOUNT)) {
        long first = sort == DetailSort.NET_SALES_AMOUNT ? 2L : 1L;
        long second = first == 1L ? 2L : 1L;
        assertThat(evidence.pageWithSort(shopEvidence, Kind.ORDERS, 1, 0, sort, false))
            .extracting(EvidenceRow::id)
            .containsExactly(first);
        assertThat(evidence.pageWithSort(shopEvidence, Kind.ORDERS, 1, 1, sort, false))
            .extracting(EvidenceRow::id)
            .containsExactly(second);
        assertThat(evidence.pageWithSort(shopEvidence, Kind.ORDERS, 1, 0, sort, true))
            .extracting(EvidenceRow::id)
            .containsExactly(second);
      }
      assertThat(
              evidence.pageWithSort(
                  shopEvidence, Kind.ORDERS, 1, 0, DetailSort.REFUND_AMOUNT, false))
          .singleElement()
          .satisfies(row -> assertThat(row.refundAmount()).isEqualByComparingTo("32"));
      assertThat(
              evidence.pageWithSort(
                  shopEvidence, Kind.REFUNDS, 1, 0, DetailSort.REFUND_AMOUNT, false))
          .extracting(EvidenceRow::refundNo)
          .containsExactly("t144-r3");
      assertThat(
              evidence.productGroupsWithSort(
                  productEvidence, ProductBreakdown.SKUS, 1, 0, DetailSort.SALES_AMOUNT, true))
          .singleElement()
          .satisfies(row -> assertThat(row.salesAmount()).isEqualByComparingTo("40"));
      assertThat(evidence.page(shopEvidence, Kind.REFUNDS, 20, 0))
          .extracting(row -> row.refundNo())
          .containsExactly("t144-r4", "t144-r3");
      assertThat(evidence.count(productEvidence, Kind.REFUNDS)).isZero();
      assertThat(evidence.countProductGroups(productEvidence, ProductBreakdown.SKUS)).isEqualTo(2);
      assertThat(evidence.productGroups(productEvidence, ProductBreakdown.SKUS, 1, 0))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.code()).isEqualTo("1:A:2");
                assertThat(row.netSalesAmount()).isEqualByComparingTo("40");
              });
      assertThat(evidence.productGroups(productEvidence, ProductBreakdown.CREATORS, 20, 0))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.code()).isEqualTo("11");
                assertThat(row.paidOrderCount()).isEqualTo(1);
                assertThat(row.netSalesAmount()).isEqualByComparingTo("68");
              });
      assertThat(evidence.daily(productEvidence))
          .singleElement()
          .satisfies(
              day -> {
                assertThat(day.day()).isEqualTo(LocalDate.of(2026, 11, 3));
                assertThat(day.sales()).isEqualByComparingTo("100");
                assertThat(day.refunds()).isEqualByComparingTo("0");
              });
      assertThat(evidence.daily(shopEvidence))
          .singleElement()
          .satisfies(
              day -> {
                assertThat(day.sales()).isEqualByComparingTo(own.sales());
                assertThat(day.refunds()).isEqualByComparingTo(own.completedRefunds());
              });
      var otherInviter = new Selection(scope, null, 10L, null, null, FROM, UNTIL);
      assertThat(evidence.daily(otherInviter)).isEmpty();

      var all = mapper.totals(new ScopeDTO(4, null, null, null, null), FROM, UNTIL);
      assertThat(all.paidOrders()).isEqualTo(3);
      assertThat(all.sales()).isEqualByComparingTo("350");

      var next =
          mapper.totals(
              new ScopeDTO(4, 9L, null, null, null), UNTIL, Instant.parse("2026-11-04T16:00:00Z"));
      assertThat(next.sales()).isEqualByComparingTo("400");
      assertThat(next.cohortRefunds()).isEqualByComparingTo("0");
      assertThat(next.completedRefunds()).isEqualByComparingTo("30");
      assertThat(next.refundedOrders()).isEqualTo(1);

      var empty = mapper.totals(new ScopeDTO(4, 9L, null, null, 10L), FROM, UNTIL);
      assertThat(empty.paidOrders()).isZero();
      assertThat(empty.sales()).isEqualByComparingTo("0");
      assertThat(empty.updatedAt()).isNull();

      var shop =
          mapper
              .rankFacts(new ScopeDTO(4, 9L, null, null, null), RankDimension.SHOP, FROM, UNTIL)
              .getFirst();
      assertThat(shop.paidOrders()).isEqualTo(1);
      assertThat(shop.spuCount()).isZero();
      assertThat(shop.skuCount()).isEqualTo(2);
      assertThat(shop.completedRefunds()).isEqualByComparingTo("20");

      var daily = session.getMapper(OrderDailyStatsMapper.class);
      var productScope = new ScopeDTO(4, 9L, null, 11L, null, java.util.List.of(1L));
      var products = daily.productFacts(productScope, "a", FROM, UNTIL);
      assertThat(products).hasSize(2);
      var product = products.stream().filter(row -> row.shopId() != null).findFirst().orElseThrow();
      assertThat(product.spu()).isEqualTo("unmapped:1:A");
      assertThat(product.paidOrders()).isEqualTo(1);
      assertThat(product.units()).isEqualTo(3);
      assertThat(product.sales()).isEqualByComparingTo("100");
      assertThat(product.cohortRefunds()).isEqualByComparingTo("32");
      assertThat(product.cohortRefundedOrders()).isEqualTo(1);
      assertThat(product.completedRefunds()).isZero();
      assertThat(daily.productFacts(productScope, "not-matching", FROM, UNTIL))
          .singleElement()
          .satisfies(total -> assertThat(total.paidOrders()).isZero());
      assertThat(mapper.sellingCreators(productScope, FROM, UNTIL)).isEqualTo(1);
      assertThat(mapper.rankFacts(productScope, RankDimension.KOL, FROM, UNTIL))
          .singleElement()
          .satisfies(row -> assertThat(row.linkCount()).isEqualTo(1));
      var dailyFacts = daily.rollup(4, FROM, UNTIL);
      assertThat(dailyFacts.stream().filter(row -> "ITEM".equals(row.grain())))
          .extracting(row -> row.skuCode())
          .containsExactlyInAnyOrder("1", "2");
      var owner =
          dailyFacts.stream()
              .filter(row -> "ORDER".equals(row.grain()) && row.ownerId() == 9)
              .findFirst()
              .orElseThrow();
      assertThat(owner.sales()).isEqualByComparingTo("100");
      assertThat(owner.units()).isEqualTo(3);
      assertThat(owner.cohortRefunds()).isEqualByComparingTo("32");
      assertThat(owner.completedRefunds()).isEqualByComparingTo("20");

      var now = Instant.now().plusSeconds(10);
      assertThat(daily.changedDays(4, Instant.EPOCH, now)).contains(LocalDate.of(2026, 11, 3));
      var rollupMapper = session.getMapper(StatsRollupMapper.class);
      var service =
          new StatsRollupService(new OrderStatsService(mapper, daily, settlements), rollupMapper);
      var day = LocalDate.of(2026, 11, 3);
      service.enqueue(4, day, day.plusDays(1), now);
      session.commit();
      assertThat(service.rebuildNext(4, now)).isTrue();
      session.rollback();
      assertThat(service.rebuildNext(4, now)).isTrue();
      session.commit();
      assertThat(service.rebuildNext(4, now)).isFalse();
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM agg_stats_daily WHERE tenant_id = 4 AND stat_date = '2026-11-03'",
                  Integer.class))
          .isEqualTo(dailyFacts.size());
    }
    jdbc.update(
        """
        INSERT INTO crm_product (id, product_code, shop_id, tenant_id, weidian_item_id, name,
          price, image_url, create_time, update_time)
        VALUES (90, 'T144-PROD', 1, 4, '678900', 'Source Alpha', 100, 'https://example.test/product.png', now(), now())
        """);
    jdbc.update("UPDATE crm_order_item SET product_id = 90 WHERE id IN (1, 2)");
    jdbc.update("UPDATE crm_order_item SET weidian_item_id = 'B', kol_id = 12 WHERE id = 2");
    jdbc.update("UPDATE crm_order SET shop_id = 2 WHERE id = 3");
    jdbc.execute(
        """
        INSERT INTO crm_order_item (
          id, tenant_id, order_id, sub_order_id, weidian_item_id, sku_id, item_name, sku_name, quantity,
          pay_amount, refund_amount, kol_id, product_id, attribution_type, create_time, update_time
        ) VALUES (4, 4, 3, 't144-copy', 'C', '4', 'C', 'SKU', 1, 200, 0, 11, 90, 1, now(), now())
        """);
    try (var session = factory.openSession()) {
      var productMapper = session.getMapper(OrderDailyStatsMapper.class);
      var visible = new ScopeDTO(4, null, null, null, null, java.util.List.of(1L, 2L));
      for (String key : java.util.Arrays.asList(null, "ALPHA", "678900", "B")) {
        assertThat(productMapper.productFacts(visible, key, FROM, UNTIL))
            .filteredOn(row -> row.spu() != null)
            .singleElement()
            .satisfies(
                row -> {
                  assertThat(row.shopId()).isNull();
                  assertThat(row.spu()).isEqualTo("product:90");
                  assertThat(row.spuId()).isEqualTo("678900");
                  assertThat(row.sales()).isEqualByComparingTo("300");
                  assertThat(row.paidOrders()).isEqualTo(2);
                  assertThat(row.kolCount()).isEqualTo(2);
                });
      }
      var shopScope = new ScopeDTO(4, null, 1L, null, null, java.util.List.of(1L));
      assertThat(session.getMapper(OrderStatsMapper.class).countShopsWithPaidOrders(visible))
          .isEqualTo(2);
      assertThat(session.getMapper(OrderStatsMapper.class).countShopsWithPaidOrders(shopScope))
          .isEqualTo(1);
      var selection = new Selection(shopScope, null, null, "product:90", "B", FROM, UNTIL);
      var evidence = session.getMapper(OrderEvidenceMapper.class);
      assertThat(evidence.count(selection, Kind.ORDERS)).isEqualTo(2);
      assertThat(evidence.page(selection, Kind.ORDERS, 20, 0))
          .allSatisfy(
              row -> {
                assertThat(row.shopId()).isEqualTo(1L);
                assertThat(row.spuId()).isEqualTo("678900");
                assertThat(row.imageUrl()).isEqualTo("https://example.test/product.png");
              });
      var creatorSearch =
          new ScopeDTO(
              4, null, 1L, null, null, java.util.List.of(1L), java.util.List.of(12L), null);
      var filtered = new Selection(creatorSearch, null, null, "product:90", null, FROM, UNTIL);
      assertThat(productMapper.productFacts(creatorSearch, null, FROM, UNTIL))
          .filteredOn(row -> row.shopId() != null)
          .singleElement()
          .satisfies(row -> assertThat(row.sales()).isEqualByComparingTo("40"));
      assertThat(evidence.count(filtered, Kind.ORDERS)).isEqualTo(1);
      var noMatch =
          new ScopeDTO(4, null, 1L, null, null, java.util.List.of(1L), java.util.List.of(), null);
      assertThat(
              evidence.count(
                  new Selection(noMatch, null, null, null, null, FROM, UNTIL), Kind.ORDERS))
          .isZero();
      assertThat(evidence.daily(selection))
          .singleElement()
          .satisfies(day -> assertThat(day.sales()).isEqualByComparingTo("100"));
    }
    measureNinetyDayQueries(jdbc, factory);
    checkCreatorCards(jdbc, factory);
    checkInviterSearch(jdbc, factory);
    checkFirstShopSpu(jdbc, factory);
    checkRankingInventory(jdbc, factory);
    checkCreatorCommissionExpenses(jdbc, factory);
    checkInviterCommissionExpenses(jdbc, factory);
    checkHistoricalOrigin(jdbc, factory);
  }

  private static void checkInviterCommissionExpenses(JdbcTemplate jdbc, SqlSessionFactory factory) {
    jdbc.execute(
        """
        INSERT INTO crm_shop (id, tenant_id, shop_name, weidian_shop_id, shop_code, status, create_time, update_time)
        VALUES (13, 4, 't144_INV_A', '14413', 'SHOP-014413', 1, now(), now()),
               (14, 5, 't144_INV_B', '14414', 'SHOP-014414', 1, now(), now());
        INSERT INTO crm_order (
          id, tenant_id, shop_id, weidian_order_id, bd_user_id, kol_id, settled_time,
          attribution_status, order_status, raw_status, order_time, pay_time, total_amount,
          pay_amount, freight, discount, source, last_sync_time, create_time, update_time
        ) VALUES (980, 4, 13, 't144-inv-980', 77, 11, NULL,
                  'ATTRIBUTED', 'PAID', '1', '2026-11-03T00:00:00Z', '2026-11-03T00:00:00Z',
                  150, 150, 0, 0, 1, now(), now(), now()),
                 (981, 4, 13, 't144-inv-981', NULL, 11, NULL,
                  'ATTRIBUTED', 'PAID', '1', '2026-11-03T00:00:00Z', '2026-11-03T00:00:00Z',
                  60, 60, 0, 0, 1, now(), now(), now()),
                 (982, 4, 13, 't144-inv-982', 77, 11, NULL,
                  'ATTRIBUTED', 'PAID', '1', '2026-11-03T00:00:00Z', '2026-11-03T00:00:00Z',
                  40, 40, 0, 0, 1, now(), now(), now()),
                 (983, 5, 14, 't144-inv-983', 77, 11, NULL,
                  'ATTRIBUTED', 'PAID', '1', '2026-11-03T00:00:00Z', '2026-11-03T00:00:00Z',
                  70, 70, 0, 0, 1, now(), now(), now());
        INSERT INTO crm_order_item (
          id, tenant_id, order_id, sub_order_id, weidian_item_id, sku_id, item_name, sku_name,
          quantity, pay_amount, refund_amount, attribution_type, kol_id, create_time, update_time
        ) VALUES (980, 4, 980, 't144-inv-i980a', 'A', '', 'Item A', '', 2, 100, 0, 1, 11, now(), now()),
                 (981, 4, 980, 't144-inv-i980b', 'B', '', 'Item B', '', 1, 50, 0, 1, 11, now(), now()),
                 (982, 4, 982, 't144-inv-i982', 'C', '', 'Item C', '', 1, 40, 0, 1, 11, now(), now()),
                 (983, 4, 981, 't144-inv-i981', 'D', '', 'Item D', '', 1, 60, 0, 1, 11, now(), now()),
                 (984, 5, 983, 't144-inv-i983', 'E', '', 'Item E', '', 1, 70, 0, 1, 11, now(), now());
        INSERT INTO crm_commission_withdrawal (
          id, tenant_id, kol_id, application_no, request_id, request_fingerprint, amount_cny,
          status, account_type, account_cipher, account_masked, account_currency, account_holder,
          actor_id, create_time, update_time
        ) VALUES (980, 4, 11, 't144-inv-w980', gen_random_uuid(), repeat('c', 64), 35,
                  'PAID', 'PAYPAL', 'v1:fixture', 'masked', 'USD', 'Fixture', 11, now(), now()),
                 (981, 4, 11, 't144-inv-w981', gen_random_uuid(), repeat('d', 64), 30,
                  'PAID', 'PAYPAL', 'v1:fixture', 'masked', 'USD', 'Fixture', 11, now(), now()),
                 (982, 5, 11, 't144-inv-w982', gen_random_uuid(), repeat('e', 64), 70,
                  'PAID', 'PAYPAL', 'v1:fixture', 'masked', 'USD', 'Fixture', 11, now(), now());
        INSERT INTO crm_commission_withdrawal_allocation (
          id, tenant_id, withdrawal_id, order_item_id, order_no, item_name, occupied_cny,
          remaining_snapshot_cny, source_released_cny, create_time
        ) VALUES (990, 4, 980, 980, 't144-inv-980', 'Item A', 10, 0, 10, now()),
                 (991, 4, 980, 981, 't144-inv-980', 'Item B', 5, 0, 5, now()),
                 (993, 4, 980, 982, 't144-inv-982', 'Item C', 20, 0, 20, now()),
                 (994, 4, 981, 983, 't144-inv-981', 'Item D', 30, 0, 30, now()),
                 (995, 5, 982, 984, 't144-inv-983', 'Item E', 70, 0, 70, now());
        INSERT INTO crm_commission_withdrawal_payment (
          id, tenant_id, withdrawal_id, request_id, request_fingerprint, amount_cny,
          actual_amount, actual_currency, paid_at, method, voucher_file_id, operator_id,
          operator_role, create_time
        ) VALUES (983, 4, 980, gen_random_uuid(), repeat('f', 64), 35, 35, 'CNY',
                  '2026-11-03T00:00:00Z', 'Fixture', 1, 1, 'SUPER_ADMIN', now()),
                 (984, 4, 981, gen_random_uuid(), repeat('0', 64), 30, 30, 'CNY',
                  '2026-11-03T00:00:00Z', 'Fixture', 1, 1, 'SUPER_ADMIN', now()),
                 (985, 5, 982, gen_random_uuid(), repeat('1', 64), 70, 70, 'CNY',
                  '2026-11-03T00:00:00Z', 'Fixture', 1, 1, 'SUPER_ADMIN', now());
        """);
    Instant paidAt = Instant.parse("2026-11-03T00:00:00Z");
    try (var session = factory.openSession()) {
      var orders = session.getMapper(OrderStatsMapper.class);
      var tenantA = new ScopeDTO(4, null, 13L, null, null);
      // Hand sum for inviter 77: 10 (item 980) + 5 (item 981, same order 980)
      // + 20 (item 982, order 982) = 35. The 30 on null bd_user_id and tenant 5's 70 are excluded.
      assertThat(orders.inviterCommissionExpenses(tenantA, FROM, UNTIL))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.inviterId()).isEqualTo(77L);
                assertThat(row.amount()).isEqualByComparingTo("35");
              });
      // from is inclusive: a payment exactly at from is included.
      assertThat(orders.inviterCommissionExpenses(tenantA, paidAt, paidAt.plusSeconds(1)))
          .singleElement()
          .satisfies(row -> assertThat(row.amount()).isEqualByComparingTo("35"));
      // until is exclusive: a payment exactly at until is excluded.
      assertThat(orders.inviterCommissionExpenses(tenantA, paidAt.minusSeconds(1), paidAt))
          .isEmpty();
      // Cross-tenant payment belongs only to its own tenant's result.
      assertThat(
              orders.inviterCommissionExpenses(
                  new ScopeDTO(5, null, 14L, null, null), paidAt, paidAt.plusSeconds(1)))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.inviterId()).isEqualTo(77L);
                assertThat(row.amount()).isEqualByComparingTo("70");
              });
    }
  }

  private static void checkHistoricalOrigin(JdbcTemplate jdbc, SqlSessionFactory factory) {
    jdbc.update("INSERT INTO crm_mother_item VALUES (4,12,'7789')");
    jdbc.update(
        "INSERT INTO crm_mother_target(tenant_id,item_id,link_id) VALUES (4,'7789',951),(4,'7789',952)");
    jdbc.update("UPDATE crm_kol_item SET valid_to=now() WHERE id=952");
    assertThat(
            jdbc.queryForObject("SELECT count(*) FROM crm_sync_link WHERE tenant_id=4", Long.class))
        .isZero();
    try (var session = factory.openSession()) {
      var scope = new ScopeDTO(4, null, 11L, null, null, java.util.List.of(11L));
      assertThat(
              session
                  .getMapper(OrderDailyStatsMapper.class)
                  .productFacts(scope, "7789", FROM, UNTIL))
          .filteredOn(p -> p.spu() != null && "7789".equals(p.spuId()))
          .singleElement()
          .satisfies(
              p -> {
                assertThat(p.units()).isEqualTo(5);
                assertThat(p.sales()).isEqualByComparingTo("500");
                assertThat(p.cohortRefunds()).isEqualByComparingTo("30");
              });
      var products = session.getMapper(com.tcrm.admin.product.mapper.ProductMapper.class);
      assertThat(products.paidSales(java.util.List.of(92L), 9L))
          .singleElement()
          .satisfies(p -> assertThat(p.quantity()).isEqualTo(5L));
      var inventory =
          new com.tcrm.admin.product.api.ProductAccessApi.RankingInventoryScope(
              4, java.util.List.of(11L), null, null, null, null, java.util.List.of(92L));
      assertThat(products.rankingInventory(inventory))
          .filteredOn(p -> p.productId() != null)
          .singleElement()
          .satisfies(p -> assertThat(p.linkedCreatorCount()).isEqualTo(1));
    }

    jdbc.update("UPDATE crm_kol_item SET valid_from=now() WHERE id=951");
    jdbc.update("UPDATE crm_mother_target SET origin='同源追溯' WHERE tenant_id=4 AND link_id=951");
    jdbc.update(
        """
        INSERT INTO crm_kol_item (id,tenant_id,kol_id,product_id,shop_id,weidian_item_id,
          source,valid_from,create_time,update_time)
        VALUES (957,4,956,92,11,'9700','COPY',now(),now(),now())
        """);
    String targets = "SELECT link_id FROM crm_sync_link WHERE tenant_id=4 AND product_id=92";
    assertThat(jdbc.queryForList(targets, Long.class)).containsExactlyInAnyOrder(951L, 957L);
    jdbc.update("UPDATE crm_kol_item SET valid_to=now() WHERE id=957");
    assertThat(jdbc.queryForList(targets, Long.class)).containsExactly(951L);
  }

  private static void checkCreatorCommissionExpenses(JdbcTemplate jdbc, SqlSessionFactory factory) {
    jdbc.execute(
        """
        INSERT INTO crm_order (
          id, tenant_id, shop_id, weidian_order_id, bd_user_id, kol_id, settled_time,
          attribution_status, order_status, raw_status, order_time, pay_time, total_amount,
          pay_amount, freight, discount, source, last_sync_time, create_time, update_time
        ) VALUES (974, 4, 1, 't144-974', 10, 11, NULL,
                  'ATTRIBUTED', 'PAID', '1', '2026-11-03T00:00:00Z', '2026-11-03T00:00:00Z',
                  200, 200, 0, 0, 1, now(), now(), now());
        INSERT INTO crm_order_item (
          id, tenant_id, order_id, sub_order_id, weidian_item_id, sku_id, item_name, sku_name,
          quantity, pay_amount, refund_amount, attribution_type, kol_id, create_time, update_time
        ) VALUES (975, 4, 2, 't144-previous', 'B', '', 'Earlier order', '', 1, 80, 0, 1, 11, now(), now()),
                 (976, 4, 974, 't144-other', 'C', '', 'Other owner', '', 1, 200, 0, 1, 11, now(), now());
        INSERT INTO crm_commission_withdrawal (
          id, tenant_id, kol_id, application_no, request_id, request_fingerprint, amount_cny,
          status, account_type, account_cipher, account_masked, account_currency, account_holder,
          actor_id, create_time, update_time
        ) VALUES (970, 4, 11, 't144-paid', gen_random_uuid(), repeat('a', 64), 30,
                  'PAID', 'PAYPAL', 'v1:fixture', 'masked', 'USD', 'Fixture', 11, now(), now());
        INSERT INTO crm_commission_withdrawal_allocation (
          id, tenant_id, withdrawal_id, order_item_id, order_no, item_name, occupied_cny,
          remaining_snapshot_cny, source_released_cny, create_time
        ) VALUES (971, 4, 970, 975, 't144-2', 'Earlier order', 12, 0, 12, now()),
                 (972, 4, 970, 976, 't144-974', 'Other owner', 18, 0, 18, now());
        INSERT INTO crm_commission_withdrawal_payment (
          id, tenant_id, withdrawal_id, request_id, request_fingerprint, amount_cny,
          actual_amount, actual_currency, paid_at, method, voucher_file_id, operator_id,
          operator_role, create_time
        ) VALUES (973, 4, 970, gen_random_uuid(), repeat('b', 64), 30, 30, 'CNY',
                  '2026-11-03T00:00:00Z', 'Fixture', 1, 1, 'SUPER_ADMIN', now());
        """);
    try (var session = factory.openSession()) {
      var orders = session.getMapper(OrderStatsMapper.class);
      assertThat(orders.inviterCommissionExpenses(new ScopeDTO(4, 9L, 1L, 11L, null), FROM, UNTIL))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.inviterId()).isEqualTo(9L);
                assertThat(row.amount()).isEqualByComparingTo("12");
              });
      assertThat(orders.creatorCommissionExpenses(new ScopeDTO(4, 9L, 1L, 11L, null), FROM, UNTIL))
          .singleElement()
          .satisfies(row -> assertThat(row.amount()).isEqualByComparingTo("12"));
      assertThat(orders.creatorCommissionExpenses(new ScopeDTO(4, 10L, 1L, 11L, null), FROM, UNTIL))
          .singleElement()
          .satisfies(row -> assertThat(row.amount()).isEqualByComparingTo("18"));
      assertThat(
              orders.creatorCommissionExpenses(new ScopeDTO(4, null, 2L, 11L, null), FROM, UNTIL))
          .isEmpty();
      assertThat(
              orders.creatorCommissionExpenses(
                  new ScopeDTO(4, null, 1L, 11L, null), UNTIL, UNTIL.plusSeconds(3600)))
          .isEmpty();
    }
  }

  private static void checkRankingInventory(JdbcTemplate jdbc, SqlSessionFactory factory) {
    jdbc.execute(
        """
        INSERT INTO crm_shop (id, tenant_id, shop_name, weidian_shop_id, shop_code, status, create_time, update_time)
        VALUES (11, 4, 't144_XD', '14411', 'SHOP-014411', 1, now(), now()),
               (12, 4, 't144_ZD', '14412', 'SHOP-014412', 1, now(), now())
        """);
    jdbc.execute(
        """
        INSERT INTO crm_kol (id, tenant_id, kol_code, name, email, status, bd_user_id, create_time, update_time)
        SELECT id, 4, 'KOL-INV' || id, 't144_inventory', 't144_inventory' || id || '@example.test',
               1, 9, now(), now()
        FROM (VALUES (951),(952),(953),(954),(956)) AS creators(id)
        """);
    jdbc.execute(
        """
        INSERT INTO crm_product (id, product_code, shop_id, tenant_id, weidian_item_id, name,
          price, status, create_time, update_time)
        VALUES (92, 'T144-UNSOLD', 12, 4, '7789', 't144 unsold', 100, 0, now(), now())
        """);
    jdbc.update("UPDATE crm_kol_item SET valid_to = CURRENT_TIMESTAMP WHERE id = 956");
    try (var session = factory.openSession()) {
      var products = session.getMapper(com.tcrm.admin.product.mapper.ProductMapper.class);
      var scope =
          new com.tcrm.admin.product.api.ProductAccessApi.RankingInventoryScope(
              4, java.util.List.of(11L, 12L), null, null, null, null, java.util.List.of(91L));
      var result = products.rankingInventory(scope);
      assertThat(result)
          .filteredOn(p -> p.productId() == null)
          .singleElement()
          .satisfies(p -> assertThat(p.totalSpuCount()).isEqualTo(2));
      assertThat(result)
          .filteredOn(p -> p.productId() != null)
          .singleElement()
          .satisfies(
              p -> {
                assertThat(p.onSaleShopCount()).isEqualTo(2);
                assertThat(p.linkedCreatorCount()).isEqualTo(4);
              });
      var evidence = session.getMapper(OrderEvidenceMapper.class);
      var selection =
          new Selection(
              new ScopeDTO(4, null, 12L, null, null, java.util.List.of(12L)),
              null,
              null,
              "product:91",
              null,
              FROM,
              UNTIL);
      var rows = evidence.page(selection, Kind.ORDERS, 20, 0);
      assertThat(rows)
          .filteredOn(row -> row.id() == 957)
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.creatorName()).isNull();
                assertThat(row.shopName()).isEqualTo("t144_ZD");
              });
      assertThat(rows)
          .filteredOn(row -> row.id() == 954)
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.creatorName()).isEqualTo("t144_inventory");
                assertThat(row.creatorCode()).startsWith("KOL-INV");
              });
      var selected =
          new com.tcrm.admin.product.api.ProductAccessApi.RankingInventoryScope(
              4, java.util.List.of(12L), 9L, null, null, "7890", java.util.List.of(91L));
      assertThat(products.rankingInventory(selected))
          .filteredOn(p -> p.productId() != null)
          .singleElement()
          .satisfies(
              p -> {
                assertThat(p.onSaleShopCount()).isEqualTo(1);
                assertThat(p.linkedCreatorCount()).isEqualTo(2);
              });
    }
  }

  private static void checkFirstShopSpu(JdbcTemplate jdbc, SqlSessionFactory factory) {
    jdbc.update(
        """
        INSERT INTO crm_product (id, product_code, shop_id, tenant_id, weidian_item_id, name,
          price, create_time, update_time)
        VALUES (91, 'T144-SPU', 11, 4, '7890', 'Product A', 100, now(), now())
        """);
    jdbc.update(
        """
        INSERT INTO crm_kol_item (id, tenant_id, kol_id, product_id, shop_id, weidian_item_id,
          valid_from, create_time, update_time)
        SELECT id, 4, id, 91, shop, item, '2026-11-01T00:00:00Z', created::timestamptz, now()
        FROM (VALUES (951,11,'8800','2026-11-01T00:00:00Z'),
                     (952,11,'9900','2026-11-02T00:00:00Z'),
                     (953,12,'9400','2026-11-01T00:00:00Z'),
                     (954,12,'9300','2026-11-02T00:00:00Z'),
                     (956,11,'9600','2026-11-02T00:00:00Z')) links(id,shop,item,created)
        """);
    jdbc.update(
        """
        INSERT INTO crm_order (id, tenant_id, shop_id, weidian_order_id, kol_id, bd_user_id,
          attribution_status, order_status, raw_status, order_time, pay_time, total_amount,
          pay_amount, freight, discount, source, last_sync_time, create_time, update_time)
        SELECT id, 4, shop, 't144-spu-' || id, kol, CASE WHEN kol IS NULL THEN NULL ELSE 9 END,
          CASE WHEN kol IS NULL THEN 'NON_KOL' ELSE 'ATTRIBUTED' END,
          'PAID', '1', '2026-11-03T00:00:00Z', '2026-11-03T00:00:00Z',
          amount, amount, 0, 0, 1, now(), now(), now()
        FROM (VALUES (951,11,NULL,100), (952,11,951,200), (953,11,952,300),
                     (954,12,954,400), (955,11,NULL,50), (957,12,956,25)) orders(id,shop,kol,amount)
        """);
    jdbc.update(
        """
        INSERT INTO crm_order_item (id, tenant_id, order_id, sub_order_id, weidian_item_id, sku_id,
          item_name, sku_name, quantity, pay_amount, refund_amount, kol_id, product_id,
          attribution_type, create_time, update_time)
        SELECT id, 4, id, 't144-spu-line-' || id, item, id::text, 'Product A', 'SKU', units, amount, 0,
          kol, product, CASE WHEN kol IS NULL THEN 3 ELSE 1 END, now(), now()
        FROM (VALUES (951,'7890',1,100,NULL,NULL), (952,'8800',2,200,951,91),
          (953,'9900',3,300,952,NULL), (954,'9300',4,400,954,91), (955,'9999',1,50,NULL,NULL),
          (957,'9350',1,25,956,91))
          lines(id,item,units,amount,kol,product)
        """);
    jdbc.update("UPDATE crm_order SET attribution_status = 'UNMATCHED' WHERE id = 957");
    jdbc.update(
        """
        INSERT INTO crm_refund (id, tenant_id, order_id, order_item_id, weidian_refund_no, amount,
          raw_status, refund_status, refund_time, finish_time, create_time, update_time)
        VALUES (951,4,953,953,'t144-spu-refund',30,'10','SUCCESS','2026-11-03T00:00:00Z',
          '2026-11-03T01:00:00Z',now(),now()),
          (952,4,953,953,'t144-spu-late-refund',50,'10','SUCCESS','2026-12-04T00:00:00Z',
          '2026-12-04T01:00:00Z',now(),now())
        """);
    try (var session = factory.openSession()) {
      var mapper = session.getMapper(OrderDailyStatsMapper.class);
      var scope = new ScopeDTO(4, null, null, null, null, java.util.List.of(11L, 12L));
      for (String keyword : java.util.Arrays.asList(null, "7890", "8800", "9900")) {
        assertThat(mapper.productFacts(scope, keyword, FROM, UNTIL))
            .filteredOn(p -> p.spu() != null)
            .singleElement()
            .satisfies(
                p -> {
                  assertThat(p.shopId()).isNull();
                  assertThat(p.spuId()).isEqualTo("7890");
                  assertThat(p.paidOrders()).isEqualTo(3);
                  assertThat(p.units()).isEqualTo(9);
                  assertThat(p.sales()).isEqualByComparingTo("900");
                  assertThat(p.cohortRefunds()).isEqualByComparingTo("30");
                });
      }
      var otherShop = new ScopeDTO(4, null, 12L, null, null, java.util.List.of(12L));
      assertThat(mapper.productFacts(otherShop, "7890", FROM, UNTIL))
          .filteredOn(p -> p.spu() != null)
          .singleElement()
          .satisfies(p -> assertThat(p.sales()).isEqualByComparingTo("400"));
      var selection = new Selection(scope, null, null, "product:91", null, FROM, UNTIL);
      var evidence = session.getMapper(OrderEvidenceMapper.class);
      assertThat(evidence.page(selection, Kind.ORDERS, 20, 0))
          .extracting(row -> row.transactionItemId())
          .containsExactlyInAnyOrder("7890", "8800", "9900", "9300", "9350");
      assertThat(evidence.page(selection, Kind.ORDERS, 20, 0))
          .filteredOn(row -> row.id() == 951)
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.spuId()).isEqualTo("7890");
                assertThat(row.transactionItemId()).isEqualTo(row.spuId());
                assertThat(row.creatorName()).isNull();
                assertThat(row.amount()).isEqualByComparingTo("100");
              });
      assertThat(evidence.count(selection, Kind.ORDERS)).isEqualTo(5);
      assertThat(evidence.productGroups(selection, ProductBreakdown.SHOPS, 20, 0))
          .extracting(row -> row.code())
          .containsExactlyInAnyOrder("11", "12");
      assertThat(evidence.page(selection, Kind.ORDERS, 20, 0))
          .filteredOn(row -> row.id() == 953)
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.amount()).isEqualByComparingTo("300");
                assertThat(row.refundAmount()).isEqualByComparingTo("30");
                assertThat(row.netTransactionAmount()).isEqualByComparingTo("270");
              });
      var productCounts = evidence.productOrderCounts(selection);
      assertThat(productCounts.paidOrders()).isEqualTo(5);
      assertThat(productCounts.refundedOrders()).isEqualTo(1);
      assertThat(evidence.page(selection, Kind.REFUNDS, 20, 0))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.spuId()).isEqualTo("7890");
                assertThat(row.transactionItemId()).isEqualTo("9900");
                assertThat(row.skuId()).isEqualTo("953");
                assertThat(row.soldUnits()).isEqualTo(3);
                assertThat(row.salesAmount()).isEqualByComparingTo("300");
                assertThat(row.amount()).isEqualByComparingTo("30");
              });
      var skus = evidence.productGroups(selection, ProductBreakdown.SKUS, 20, 0);
      assertThat(skus)
          .filteredOn(row -> "953".equals(row.skuId()))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.paidOrderCount()).isEqualTo(1);
                assertThat(row.units()).isEqualTo(3);
                assertThat(row.salesAmount()).isEqualByComparingTo("300");
                assertThat(row.completedRefundAmount()).isEqualByComparingTo("30");
                assertThat(row.netSalesAmount()).isEqualByComparingTo("270");
              });
      assertThat(skus)
          .filteredOn(row -> "954".equals(row.skuId()))
          .singleElement()
          .satisfies(row -> assertThat(row.units()).isEqualTo(4));
      var store = new ScopeDTO(4, null, 11L, null, null, java.util.List.of(11L));
      var counts =
          evidence.shopCreatorCounts(new Selection(store, null, null, null, null, FROM, UNTIL));
      assertThat(counts.selling()).isEqualTo(2);
      assertThat(counts.total()).isEqualTo(3);
      var stats = session.getMapper(OrderStatsMapper.class);
      assertThat(stats.totals(store.withProductKeyword("7890"), FROM, UNTIL).sales())
          .isEqualByComparingTo("600");
      assertThat(stats.rankFacts(store, RankDimension.SHOP, FROM, UNTIL))
          .singleElement()
          .satisfies(row -> assertThat(row.spuCount()).isEqualTo(1));
    }
  }

  private static void checkInviterSearch(JdbcTemplate jdbc, SqlSessionFactory factory) {
    jdbc.execute(
        """
        INSERT INTO sys_user (id, username, password_hash, nickname, role, status, create_time, update_time)
        VALUES (9501,'t144_north_bd','!','North','MEMBER',1,now(),now()),
               (9502,'t144_south_bd','!','South','MEMBER',1,now(),now())
        """);
    jdbc.execute(
        """
        INSERT INTO sys_user_tenant (id, user_id, tenant_id, role, data_scope, status, create_time, update_time)
        VALUES (9501,9501,4,'STAFF','OWN',0,now(),now()), (9502,9502,5,'STAFF','OWN',1,now(),now())
        """);
    try (var session = factory.openSession()) {
      var members = session.getMapper(SysUserTenantMapper.class);
      assertThat(members.findMemberIdsByKeyword(4L, "9501")).containsExactly(9501L);
      assertThat(members.findMemberIdsByKeyword(4L, "NORTH")).containsExactly(9501L);
      assertThat(members.findMemberIdsByKeyword(4L, "south")).isEmpty();
      var scope =
          new ScopeDTO(4, null, 1L, null, null, java.util.List.of(1L), null, java.util.List.of(9L));
      var stats = session.getMapper(OrderStatsMapper.class);
      assertThat(stats.totals(scope, FROM, UNTIL).sales()).isEqualByComparingTo("100");
      var evidence = session.getMapper(OrderEvidenceMapper.class);
      assertThat(
              evidence.count(
                  new Selection(scope, null, null, null, null, FROM, UNTIL), Kind.ORDERS))
          .isEqualTo(2);
    }
  }

  private static void checkCreatorCards(JdbcTemplate jdbc, SqlSessionFactory factory) {
    jdbc.execute(
        """
        INSERT INTO crm_kol (id, tenant_id, kol_code, name, email, country, create_time, update_time)
        VALUES (701, 4, 'KOL-AAA701', 'Fixture', 't144-701@example.test', 'US', '2026-11-01T00:00:00Z', now()),
               (702, 4, 'KOL-AAA702', 'Fixture', 't144-702@example.test', 'US', '2026-11-01T00:00:00Z', now())
        """);
    jdbc.update("UPDATE crm_kol SET status = 0 WHERE id = 701");
    jdbc.update(
        """
        INSERT INTO crm_kol_reporting_status (tenant_id, kol_id, enabled, changed_at, baseline)
        VALUES (4, 702, TRUE, '2026-11-04T00:00:00Z', TRUE)
        """);
    jdbc.execute(
        """
        INSERT INTO crm_commission_item_state (id, tenant_id, order_id, order_item_id, kol_id,
          source_key, source_version, basis_cny, successful_refund_cny, basis_includes_refund,
          settlement_state, verified, accrued_commission_cny, release_basis, create_time, update_time)
        VALUES (701, 4, 1, 1, 11, 't144-card-state', 'refund', 100, 20, FALSE,
            'CONFIRMED', TRUE, 8, 'CONFIRMED', now(), now()),
          (702, 4, 1, 2, 11, 't144-card-state-2', 'initial', 40, 0, FALSE,
            'CONFIRMED', TRUE, 0, 'CONFIRMED', now(), now())
        """);
    jdbc.execute(
        """
        INSERT INTO crm_commission_item_revision (id, tenant_id, item_state_id, source_version,
          basis_cny, successful_refund_cny, rate, accrued_cny, delta_cny, release_basis, create_time)
        VALUES (701, 4, 701, 'initial', 100, 0, .10, 10, 0, 'CONFIRMED', '2026-11-03T00:00:00Z'),
               (702, 4, 701, 'refund', 100, 20, .10, 8, 0, 'CONFIRMED', '2026-11-04T00:00:00Z')
        """);
    // The cards sum a whole order only when every live line carries this creator's snapshot.
    jdbc.update("UPDATE crm_order_item SET kol_id = 11 WHERE id = 2");
    try (var session = factory.openSession()) {
      var kols = session.getMapper(KolMapper.class);
      kols.recordReportingStatus(4L, 701L, false, UNTIL);
      assertThat(kols.countEnabledDuring(4, java.util.List.of(701L), FROM, UNTIL)).isEqualTo(1L);
      assertThat(kols.countEnabledDuring(4, java.util.List.of(701L), UNTIL, UNTIL.plusSeconds(60)))
          .isZero();
      assertThat(kols.countEnabledDuring(4, java.util.List.of(702L), FROM, UNTIL)).isNull();
      var orders = session.getMapper(OrderStatsMapper.class);
      var scoped = new ScopeDTO(4, 9L, 1L, null, null, java.util.List.of(1L));
      assertThat(orders.creatorSpuCount(scoped, FROM, UNTIL)).isEqualTo(1);
      var commission = orders.creatorCommission(scoped, FROM, UNTIL);
      assertThat(commission.total()).isEqualByComparingTo("8");
      assertThat(commission.clawback()).isEqualByComparingTo("2");
      assertThat(orders.creatorRankingCommissions(scoped, FROM, UNTIL))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.creatorId()).isEqualTo(11L);
                assertThat(row.estimated()).isEqualByComparingTo("8");
              });
      assertThat(orders.creatorRankingCommissions(scoped, null, UNTIL))
          .singleElement()
          .satisfies(row -> assertThat(row.total()).isEqualByComparingTo("8"));
      assertThat(orders.inviterCreatorCommissions(scoped, FROM, UNTIL))
          .singleElement()
          .satisfies(
              value -> {
                assertThat(value.creatorId()).isEqualTo(11L);
                assertThat(value.total()).isEqualByComparingTo("8");
              });
      assertThat(orders.inviterCommissions(scoped, FROM, UNTIL))
          .singleElement()
          .satisfies(
              value -> {
                assertThat(value.inviterId()).isEqualTo(9L);
                assertThat(value.estimated()).isEqualByComparingTo("8");
                assertThat(value.actual()).isZero();
              });
      var affiliate = new ScopeDTO(4, 9L, 1L, null, null, null, null, null, null, true);
      jdbc.update("UPDATE crm_order_item SET kol_id = NULL WHERE id = 2");
      session.clearCache();
      assertThat(orders.unsettledCommission(affiliate, FROM, UNTIL)).isEqualByComparingTo("8");
      jdbc.update(
          "UPDATE crm_commission_item_state SET released_commission_cny = 9 WHERE id = 701");
      session.clearCache();
      assertThat(orders.creatorCommission(scoped, FROM, UNTIL)).isNull();
      jdbc.update("UPDATE crm_order_item SET kol_id = 11 WHERE id = 2");
      session.clearCache();
      assertThat(orders.creatorCommission(scoped, FROM, UNTIL).total()).isEqualByComparingTo("8");
      // Restore the workbench fixture: the second line has no creator attribution.
      jdbc.update("UPDATE crm_order_item SET kol_id = NULL WHERE id = 2");
      jdbc.update(
          "UPDATE crm_commission_item_state SET released_commission_cny = 8 WHERE id = 701");
      session.clearCache();
      assertThat(orders.unsettledCommission(affiliate, FROM, UNTIL)).isZero();
      var commissionWindow = orders.commissionWindow(affiliate, FROM, UNTIL);
      assertThat(commissionWindow.todayAmount()).isEqualByComparingTo("8");
      assertThat(commissionWindow.totalAmount()).isEqualByComparingTo("8");
      var salesWindow = orders.salesWindow(affiliate, FROM, UNTIL);
      assertThat(orders.workbenchRanks(affiliate, RankDimension.SHOP, null, UNTIL))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.entityId()).isEqualTo(1);
                assertThat(row.quantity()).isEqualTo(salesWindow.totalOrders());
                assertThat(row.amount()).isEqualByComparingTo(salesWindow.totalAmount());
              });
      assertThat(orders.workbenchRanks(affiliate, RankDimension.KOL, null, UNTIL))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.entityId()).isEqualTo(11);
                assertThat(row.quantity()).isEqualTo(2);
                assertThat(row.amount()).isEqualByComparingTo(salesWindow.totalAmount());
              });
      assertThat(orders.workbenchRanks(affiliate, RankDimension.SHOP, FROM, UNTIL))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.quantity()).isEqualTo(salesWindow.todayOrders());
                assertThat(row.amount()).isEqualByComparingTo(salesWindow.todayAmount());
              });
      assertThat(orders.workbenchRanks(affiliate, RankDimension.KOL, FROM, UNTIL))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.quantity()).isEqualTo(2);
                assertThat(row.amount()).isEqualByComparingTo(salesWindow.todayAmount());
              });
      for (RankDimension dimension : new RankDimension[] {RankDimension.SHOP, RankDimension.KOL}) {
        assertThat(orders.workbenchRanks(affiliate, dimension, UNTIL, UNTIL)).isEmpty();
      }
      var today = orders.totals(affiliate, FROM, UNTIL);
      assertThat(salesWindow.todayAmount()).isEqualByComparingTo(today.sales());
      assertThat(salesWindow.todayOrders()).isEqualTo(today.paidOrders());
      var nextDay = orders.salesWindow(affiliate, UNTIL, UNTIL.plusSeconds(60));
      assertThat(nextDay.todayOrders()).isZero();
      assertThat(nextDay.totalOrders()).isEqualTo(salesWindow.todayOrders());
      jdbc.update("UPDATE crm_order_item SET kol_id = 11 WHERE id = 2");
      jdbc.update(
          "UPDATE crm_order_item SET item_name = 'Other', weidian_item_id = 'B', product_id = NULL WHERE id = 2");
      jdbc.update("UPDATE crm_order_item SET item_name = 'Single selected item' WHERE id = 1");
      var productScope = scoped.withProductKeyword("Single selected item");
      session.clearCache();
      var selected = orders.totals(productScope, FROM, UNTIL);
      assertThat(selected.paidOrders()).isEqualTo(1L);
      assertThat(selected.units()).isEqualTo(2L);
      assertThat(selected.sales()).isEqualByComparingTo("60");
      assertThat(selected.cohortRefunds()).isEqualByComparingTo("32");
      assertThat(orders.rankFacts(productScope, RankDimension.INVITER, FROM, UNTIL))
          .singleElement()
          .satisfies(value -> assertThat(value.sales()).isEqualByComparingTo("60"));
      assertThat(orders.bestCreators(productScope, FROM, UNTIL))
          .singleElement()
          .satisfies(
              value -> {
                assertThat(value.inviterId()).isEqualTo(9L);
                assertThat(value.creatorId()).isEqualTo(11L);
                assertThat(value.netSalesAmount()).isEqualByComparingTo("28");
              });
      assertThat(orders.inviterCommissions(productScope, FROM, UNTIL))
          .singleElement()
          .satisfies(
              value -> {
                assertThat(value.estimated()).isZero();
                assertThat(value.actual()).isEqualByComparingTo("8");
              });
      assertThat(orders.inviterCreatorCommissions(productScope, FROM, UNTIL))
          .singleElement()
          .satisfies(value -> assertThat(value.total()).isEqualByComparingTo("8"));
      assertThat(orders.inviterCommissions(scoped.withProductKeyword("Other"), FROM, UNTIL))
          .singleElement()
          .satisfies(value -> assertThat(value.actual()).isZero());
      var evidence = session.getMapper(OrderEvidenceMapper.class);
      var selection = new Selection(productScope, null, 9L, null, null, FROM, UNTIL);
      assertThat(evidence.count(selection, Kind.ORDERS)).isEqualTo(1L);
      assertThat(evidence.daily(selection))
          .singleElement()
          .satisfies(day -> assertThat(day.sales()).isEqualByComparingTo("60"));
      jdbc.update("UPDATE crm_commission_item_state SET is_deleted = TRUE WHERE id = 702");
      session.clearCache();
      assertThat(orders.inviterCommissions(productScope, FROM, UNTIL)).isEmpty();
      assertThat(orders.inviterCreatorCommissions(productScope, FROM, UNTIL)).isEmpty();
      assertThat(orders.creatorCommission(productScope, FROM, UNTIL)).isNull();
      assertThat(orders.creatorCommission(new ScopeDTO(4, 10L, null, null, null), FROM, UNTIL))
          .isNull();
    }
  }

  private static void measureNinetyDayQueries(JdbcTemplate jdbc, SqlSessionFactory factory) {
    jdbc.execute(
        """
        INSERT INTO crm_order (
          id, tenant_id, shop_id, weidian_order_id, bd_user_id, kol_id, attribution_status,
          order_status, raw_status, order_time, pay_time, total_amount, pay_amount, freight,
          discount, source, last_sync_time, create_time, update_time
        )
        SELECT g+1000000, 20, g%5+1, 't144-perf-'||g, g%10+1, g%2000+1, 'ATTRIBUTED',
               'PAID', '1', '2026-08-06T00:00:00Z', '2026-08-06T00:00:00Z'::timestamptz
                 + (g%90)*interval '1 day', 100, 100, 0, 0, 1, now(), now(), now()
        FROM generate_series(1,100000) g
        """);
    jdbc.execute(
        """
        INSERT INTO crm_order_item (
          id, tenant_id, order_id, sub_order_id, weidian_item_id, sku_id, item_name, sku_name,
          quantity, pay_amount, refund_amount, attribution_type, create_time, update_time
        )
        SELECT g+2000000, 20, (g-1)/2+1000001, 't144-perf-line-'||g,
               'I'||(g%400), 'S'||(g%800), 'Item', 'SKU', 1, 50, 0, 1, now(), now()
        FROM generate_series(1,200000) g
        """);
    jdbc.execute("ANALYZE crm_order");
    jdbc.execute("ANALYZE crm_order_item");
    jdbc.execute("ANALYZE crm_refund");
    var scope = new ScopeDTO(20, null, null, null, null);
    var from = Instant.parse("2026-08-05T16:00:00Z");
    var until = Instant.parse("2026-11-03T16:00:00Z");
    try (var session = factory.openSession()) {
      var mapper = session.getMapper(OrderStatsMapper.class);
      long started = System.nanoTime();
      var totals = mapper.totals(scope, from, until);
      long totalsMillis = (System.nanoTime() - started) / 1_000_000;
      assertThat(totals.paidOrders()).isEqualTo(100000);
      assertThat(totals.units()).isEqualTo(200000);
      started = System.nanoTime();
      var rank = mapper.rankFacts(scope, RankDimension.KOL, from, until);
      long rankMillis = (System.nanoTime() - started) / 1_000_000;
      assertThat(rank).hasSize(2000);
      assertThat(rank.stream().mapToLong(row -> row.paidOrders()).sum()).isEqualTo(100000);
      LOG.info(
          "Task 144 scale fixture: overview {} ms, creator grouping {} ms",
          totalsMillis,
          rankMillis);
    }
    for (String name : new String[] {"totals", "rankFacts"}) {
      var statement =
          factory
              .getConfiguration()
              .getMappedStatement(OrderStatsMapper.class.getName() + "." + name);
      var params =
          Map.of("scope", scope, "from", from, "until", until, "dimension", RankDimension.KOL);
      var bound = statement.getBoundSql(params);
      jdbc.execute(
          (ConnectionCallback<Void>)
              connection -> {
                try (var query =
                    connection.prepareStatement("EXPLAIN (ANALYZE, BUFFERS) " + bound.getSql())) {
                  new DefaultParameterHandler(statement, params, bound).setParameters(query);
                  try (var plan = query.executeQuery()) {
                    while (plan.next()) {
                      LOG.info("Task 144 {} plan: {}", name, plan.getString(1));
                    }
                  }
                }
                return null;
              });
    }
  }
}
