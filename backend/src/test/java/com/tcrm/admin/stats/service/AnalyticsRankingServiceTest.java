package com.tcrm.admin.stats.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tcrm.admin.commission.api.CreatorBalanceApi;
import com.tcrm.admin.commission.api.CreatorPrepayApi;
import com.tcrm.admin.kol.api.KolApi;
import com.tcrm.admin.kol.api.KolOwnershipApi;
import com.tcrm.admin.kol.api.KolOwnershipDTO;
import com.tcrm.admin.kol.api.KolRefDTO;
import com.tcrm.admin.order.api.OrderStatsApi;
import com.tcrm.admin.order.api.OrderStatsApi.ProductFactsDTO;
import com.tcrm.admin.order.api.OrderStatsApi.RankDimension;
import com.tcrm.admin.order.api.OrderStatsApi.RankFactsDTO;
import com.tcrm.admin.order.api.OrderStatsApi.ScopeDTO;
import com.tcrm.admin.order.api.OrderStatsApi.TotalsDTO;
import com.tcrm.admin.product.api.ProductAccessApi;
import com.tcrm.admin.product.api.ProductAccessApi.ProductRefDTO;
import com.tcrm.admin.product.api.ShopAccessApi;
import com.tcrm.admin.product.api.ShopAccessDTO;
import com.tcrm.admin.security.api.AccountDTO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.stats.service.AnalyticsRankingService.Board;
import com.tcrm.admin.stats.service.AnalyticsRankingService.CreatorStatus;
import com.tcrm.admin.stats.service.AnalyticsRankingService.Row;
import com.tcrm.admin.stats.service.StatsOverviewService.FilterDTO;
import com.tcrm.admin.system.api.BdUserApi;
import com.tcrm.admin.system.api.BdUserDTO;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnalyticsRankingServiceTest {
  private static final BigDecimal ZERO = BigDecimal.ZERO;
  private static final LocalDate DAY = LocalDate.of(2026, 11, 3);
  private static final Instant FROM = Instant.parse("2026-11-02T16:00:00Z");
  private static final FilterDTO FILTER = new FilterDTO(DAY, DAY, null, null, null, null);
  private final OrderStatsApi orders = mock(OrderStatsApi.class);
  private final KolApi creators = mock(KolApi.class);
  private final KolOwnershipApi ownership = mock(KolOwnershipApi.class);
  private final CreatorPrepayApi prepays = mock(CreatorPrepayApi.class);
  private final CreatorBalanceApi balances = mock(CreatorBalanceApi.class);
  private final BdUserApi inviters = mock(BdUserApi.class);
  private final ShopAccessApi shops = mock(ShopAccessApi.class);
  private final ProductAccessApi catalog = mock(ProductAccessApi.class);
  private final AccountDTO account = mock(AccountDTO.class);
  private final CurrentUserContext current = mock(CurrentUserContext.class);
  private final AnalyticsRankingService service =
      new AnalyticsRankingService(
          new StatsOverviewService(orders, current, creators, inviters),
          orders,
          shops,
          catalog,
          creators,
          inviters,
          ownership,
          prepays,
          balances);

  @BeforeEach
  void setup() {
    when(current.user()).thenReturn(account);
    when(account.tenantId()).thenReturn(40L);
    when(account.id()).thenReturn(9L);
    when(shops.listShops()).thenReturn(List.of(new ShopAccessDTO(1L, "Shop", "wd", 1, "SHOP1")));
    when(orders.totals(any(), any(), any()))
        .thenReturn(new TotalsDTO(2, 4, ZERO, ZERO, ZERO, 0, FROM));
  }

  @Test
  void sortsAllThreeRankingsByPaymentCohortInsteadOfCompletionPeriodRefunds() {
    var first = mock(Row.class);
    var second = mock(Row.class);
    when(first.metrics())
        .thenReturn(
            new StatsOverviewService.MetricsDTO(
                1,
                3,
                new BigDecimal("100"),
                new BigDecimal("20"),
                new BigDecimal("90"),
                new BigDecimal("80"),
                1,
                null,
                null,
                null));
    when(second.metrics())
        .thenReturn(
            new StatsOverviewService.MetricsDTO(
                1,
                3,
                new BigDecimal("100"),
                new BigDecimal("30"),
                new BigDecimal("10"),
                new BigDecimal("70"),
                1,
                null,
                null,
                null));
    for (var board : Board.values()) {
      assertThat(
              List.of(first, second).stream()
                  .sorted(
                      AnalyticsRankingService.comparator(
                          board, new StatsRanking(1, 20, true), "cohortRefundAmount")))
          .containsExactly(second, first);
      assertThat(
              List.of(first, second).stream()
                  .sorted(
                      AnalyticsRankingService.comparator(
                          board, new StatsRanking(1, 20, false), "cohortRefundAmount")))
          .containsExactly(first, second);
    }
  }

  @Test
  void productTop100IsSelectedBeforeDisplaySortAndPaging() {
    var facts = new java.util.ArrayList<>(List.of(product(null, null, 101, 5151)));
    for (int i = 1; i <= 101; i++) {
      facts.add(product(1L, "P" + i, 1, i));
    }
    when(orders.productFacts(any(), any(), any(), any())).thenReturn(facts);
    var result = service.query(Board.PRODUCT, FILTER, null, 1, 20, "salesAmount", "asc");
    assertThat(result.ranking().total()).isEqualTo(100);
    assertThat(result.ranking().items().getFirst().rank()).isEqualTo(100);
    assertThat(result.summary().metrics().paidOrderCount()).isEqualTo(101);
    assertThat(service.query(Board.PRODUCT, FILTER, null, 6, 20, null, null).ranking().items())
        .isEmpty();
  }

  @Test
  void keepsProductBusinessRankOnAlternateSortAndUsesCohortOrderRate() {
    var total = product(null, null, 3, 100);
    when(orders.productFacts(any(), any(), any(), any()))
        .thenReturn(List.of(total, product(1L, "B", 1, 40), product(1L, "A", 2, 60)));
    when(orders.productFacts(any(), any(), any(), eq(FROM)))
        .thenReturn(
            List.of(
                total, product(1L, "B", 1, 70), product(1L, "A", 2, 30), product(1L, "C", 1, 20)));
    when(catalog.listProducts(List.of(50L)))
        .thenReturn(
            List.of(
                new ProductRefDTO(
                    50L, "P1", "Item", "https://example.test/a", 1, "Category", "source-50")));
    when(catalog.rankingInventory(any()))
        .thenReturn(
            List.of(
                new com.tcrm.admin.product.api.ProductAccessApi.RankingInventory(null, 5, 0, 0),
                new com.tcrm.admin.product.api.ProductAccessApi.RankingInventory(50L, 0, 3, 4)));
    var result = service.query(Board.PRODUCT, FILTER, "item", 1, 20, "salesAmount", "asc");
    assertThat(result.summary().metrics().paidOrderCount()).isEqualTo(3);
    assertThat(result.summary().totalSpuCount()).isEqualTo(5);
    assertThat(result.ranking().items().getFirst().onSaleShopCount()).isEqualTo(3);
    assertThat(result.ranking().items().getFirst().linkedCreatorCount()).isEqualTo(4);
    assertThatThrownBy(() -> service.query(Board.PRODUCT, FILTER, null, 1, 20, "rank", "desc"))
        .isInstanceOf(BusinessException.class);
    assertThat(result.ranking().items()).extracting(Row::rank).containsExactly(2, 1);
    assertThat(result.ranking().items().getLast().metrics().periodRefundedOrderRate())
        .isEqualByComparingTo("0.5");
    assertThat(result.ranking().items().getFirst().sourceItemId()).isEqualTo("source-50");
    assertThat(result.ranking().items().getFirst().code()).isEqualTo("B");
    for (String key :
        List.of(
            "refundedOrderCount",
            "kolCount",
            "paidOrderCount",
            "units",
            "salesAmount",
            "cohortRefundAmount",
            "completedRefundAmount",
            "netSalesAmount",
            "periodRefundedOrderRate")) {
      assertThat(service.query(Board.PRODUCT, FILTER, null, 1, 20, key, "asc").ranking().total())
          .isEqualTo(2);
    }
    assertThatThrownBy(
            () -> service.query(Board.PRODUCT, FILTER, null, 1, 20, "averageOrderAmount", null))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void creatorTop100UsesSelectedMetricWithoutCappingIncome() {
    var ids = java.util.stream.LongStream.rangeClosed(1, 101).boxed().toList();
    when(creators.listAll())
        .thenReturn(
            ids.stream().map(id -> new KolRefDTO(id, "K" + id, "Creator" + id, true, 9L)).toList());
    when(orders.rankFacts(any(), any(), any(), any()))
        .thenReturn(ids.stream().map(id -> person(id, id)).toList());
    var result = service.query(Board.CREATOR, FILTER, null, 5, 20, "salesAmount", "desc");
    assertThat(result.ranking().total()).isEqualTo(100);
    assertThat(result.ranking().items().getLast().entityId()).isEqualTo(2L);
    assertThat(service.income(FILTER, null, 1, 20, null, null).ranking().total()).isEqualTo(101);
  }

  @Test
  void creatorSocialSearchScopesRankAndTotalsAndOwnOptions() {
    var a = new KolRefDTO(11L, "K1", "Alice", true, 9L);
    var b = new KolRefDTO(12L, "K2", "Bettina", false, 9L);
    when(account.ownScope()).thenReturn(true);
    when(creators.listByBdUserId(9L)).thenReturn(List.of(a, b));
    when(creators.analyticsProfiles(any(), any()))
        .thenReturn(
            Map.of(
                11L,
                new KolApi.AnalyticsProfileDTO(List.of("creator-abc"), "TikTok", "PROMOTING")));
    when(current.effectivePermissions(account)).thenReturn(List.of("commission:view"));
    when(creators.listRatesByIds(any()))
        .thenReturn(List.of(new com.tcrm.admin.kol.api.KolRateDTO(11L, "0.1500")));
    when(inviters.listByIds(any())).thenReturn(List.of(new BdUserDTO(9L, "bd", null, true)));
    when(orders.rankFacts(any(), any(), any(), any()))
        .thenReturn(List.of(person(11, 2), person(12, 0)));
    var result = service.query(Board.CREATOR, FILTER, "ABC", 1, 20, "spuCount", "asc");
    assertThat(result.summary().activeCount()).isEqualTo(1);
    assertThat(result.ranking().items())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.name()).isEqualTo("Alice");
              assertThat(row.primaryPlatform()).isEqualTo("TikTok");
              assertThat(row.relationStatus()).isEqualTo("PROMOTING");
              assertThat(row.linkCount()).isEqualTo(1);
              assertThat(row.commissionRate()).isEqualByComparingTo("0.15");
            });
    org.mockito.Mockito.verify(orders, org.mockito.Mockito.atLeastOnce())
        .totals(
            org.mockito.ArgumentMatchers.argThat(
                s -> s.ownerId().equals(9L) && s.matchedKolIds().equals(List.of(11L))),
            any(),
            any());
    assertThat(service.options().creators()).hasSize(2);
    for (String key : List.of("averageOrderAmount", "amountRefundRate", "commissionRate")) {
      var all = service.query(Board.CREATOR, FILTER, null, 1, 20, key, "desc");
      assertThat(all.ranking().items()).extracting(Row::id).containsExactly("11", "12");
    }
  }

  @Test
  void invitationConversionKeepsOriginalInviterAndCurrentAssignmentSeparate() {
    var a = new KolRefDTO(11L, "K1", "Alice", true, 10L);
    var b = new KolRefDTO(12L, "K2", "Bettina", false, 9L);
    var bd1 = new BdUserDTO(9L, "bd1", "First", true);
    var bd2 = new BdUserDTO(10L, "bd2", "Second", true);
    when(creators.listAll()).thenReturn(List.of(a, b));
    when(creators.listByIdsIncludingDeleted(any())).thenReturn(List.of(a, b));
    when(inviters.listUsable()).thenReturn(List.of(bd1, bd2));
    when(inviters.listByIds(any())).thenReturn(List.of(bd1, bd2));
    when(ownership.createdBetween(any(), any()))
        .thenReturn(
            List.of(
                new KolOwnershipDTO(11L, 10L, FROM, null),
                new KolOwnershipDTO(11L, 9L, FROM.minusSeconds(1), FROM),
                new KolOwnershipDTO(12L, null, FROM, null)));
    when(orders.rankFacts(any(), any(), any(), any()))
        .thenReturn(List.of(person(9, 1), person(10, 1), person(0, 1)));
    when(orders.sellingCreators(any(), any(), any())).thenReturn(1L);
    var result = service.query(Board.INVITER, FILTER, null, 1, 20, "invitedCount", "desc");
    assertThat(result.summary().invitedCount()).isEqualTo(1);
    assertThat(result.summary().effectiveCount()).isEqualTo(1);
    assertThat(result.summary().sellingCreatorCount()).isEqualTo(1);
    assertThat(result.summary().sellingCount()).isEqualTo(2);
    assertThat(result.ranking().items()).extracting(Row::id).containsExactly("9", "10", "0");
    assertThat(
            service
                .query(Board.INVITER, FILTER, "bd2", 1, 20, "effectiveCount", "asc")
                .ranking()
                .items())
        .extracting(Row::id)
        .containsExactly("10");
    assertThat(service.options().inviters()).hasSize(2);
  }

  @Test
  void showsPaidPrepaysForTheOriginalApplicantEvenWithoutSales() {
    var bd = new BdUserDTO(9L, "bd1", "Original", true);
    var other = new BdUserDTO(10L, "bd2", "Current", true);
    when(inviters.listUsable()).thenReturn(List.of(bd, other));
    when(inviters.listByIds(any())).thenReturn(List.of(bd, other));
    when(creators.listAll()).thenReturn(List.of(new KolRefDTO(11L, "K1", "Alice", true, 10L)));
    var until = new StatsPeriod(DAY, DAY).until();
    when(prepays.paidByApplicant(any(), eq(null), eq(FROM), eq(until)))
        .thenReturn(Map.of(9L, new BigDecimal("75.00")));

    var unauthorized = service.query(Board.INVITER, FILTER, null, 1, 20, null, null);
    assertThat(unauthorized.ranking().items()).allMatch(row -> row.totalExpense() == null);
    assertThat(unauthorized.ranking().items()).allMatch(row -> row.prepayExpense() == null);
    assertThat(unauthorized.unavailable())
        .anyMatch(
            f -> f.field().equals("prepayExpense") && f.reason().equals("COMMISSION_FORBIDDEN"));
    org.mockito.Mockito.verifyNoInteractions(prepays);

    when(current.effectivePermissions(account)).thenReturn(List.of("commission:view"));
    var result = service.query(Board.INVITER, FILTER, null, 1, 20, "invitedCount", "desc");
    assertThat(result.ranking().items())
        .hasSize(2)
        .allSatisfy(
            row ->
                assertThat(row.prepayExpense())
                    .isEqualByComparingTo(row.entityId() == 9L ? "75.00" : "0.00"));
    assertThat(result.unavailable()).noneMatch(f -> f.field().equals("prepayExpense"));
    when(orders.inviterCommissionExpenses(any(), eq(FROM), eq(until)))
        .thenReturn(List.of(new OrderStatsApi.InviterExpense(9L, new BigDecimal("25.10"))));
    assertThat(service.query(Board.INVITER, FILTER, null, 1, 20, null, null).ranking().items())
        .allSatisfy(
            row ->
                assertThat(row.totalExpense())
                    .isEqualByComparingTo(row.entityId() == 9L ? "100.10" : "0"));
  }

  @Test
  void filtersInviterProductSalesAndHonorsCommissionAccess() {
    var bd = new BdUserDTO(9L, "bd1", "First", true);
    var creator = new KolRefDTO(11L, "K1", "Alice", true, 9L);
    var filter = new FilterDTO(DAY, DAY, null, null, null, null, null, null, " Source  ");
    var scope = new ScopeDTO(40, null, null, null, null).withProductKeyword("Source");
    var until = new StatsPeriod(DAY, DAY).until();
    when(inviters.listUsable()).thenReturn(List.of(bd));
    when(inviters.listByIds(any())).thenReturn(List.of(bd));
    when(creators.listAll()).thenReturn(List.of(creator));
    when(creators.listByIdsIncludingDeleted(List.of(11L))).thenReturn(List.of(creator));
    when(orders.rankFacts(eq(scope), eq(RankDimension.INVITER), eq(FROM), eq(until)))
        .thenReturn(List.of(person(9, 1)));
    when(orders.bestCreators(scope, FROM, until))
        .thenReturn(List.of(new OrderStatsApi.BestCreatorDTO(9L, 11L, BigDecimal.TEN)));
    var unauthorized = service.query(Board.INVITER, filter, null, 1, 20, null, null);
    assertThat(unauthorized.summary().inviterCards().totalCommission()).isNull();
    org.mockito.Mockito.verify(orders, org.mockito.Mockito.never())
        .inviterCommissions(any(), any(), any());
    when(current.effectivePermissions(account)).thenReturn(List.of("commission:view"));
    when(orders.inviterCommissions(scope, FROM, until))
        .thenReturn(
            List.of(
                new OrderStatsApi.InviterCommissionDTO(
                    9L, new BigDecimal("3"), new BigDecimal("5"))));
    var result =
        service.query(Board.INVITER, filter, null, 1, 20, "totalEstimatedCommission", "desc");
    assertThat(result.meta().filters().productKeyword()).isEqualTo("Source");
    assertThat(result.summary().inviterCards().totalCommission()).isEqualByComparingTo("8");
    assertThat(result.unavailable())
        .noneMatch(field -> field.field().equals("totalEstimatedCommission"));
    when(orders.inviterCommissionExpenses(any(), eq(FROM), eq(until)))
        .thenReturn(List.of(new OrderStatsApi.InviterExpense(9L, new BigDecimal("25.10"))));
    var scopedResult =
        service.query(Board.INVITER, filter, null, 1, 20, "totalEstimatedCommission", "desc");
    assertThat(scopedResult.ranking().items())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.bestCreator().name()).isEqualTo("Alice");
              assertThat(row.bestCreator().code()).isEqualTo("K1");
              assertThat(row.bestCreator().netSalesAmount()).isEqualByComparingTo("10");
              assertThat(row.totalEstimatedCommission()).isEqualByComparingTo("8");
              assertThat(row.prepayExpense()).isNull();
              assertThat(row.totalExpense()).isNull();
            });
    assertThat(scopedResult.unavailable())
        .noneMatch(
            field -> field.field().equals("prepayExpense") || field.field().equals("totalExpense"));
  }

  @Test
  void shouldReturnNullPrepayAndTotalExpense_whenShopOrProductFilterCannotAttributePrepay() {
    var bd = new BdUserDTO(9L, "bd1", "First", true);
    when(inviters.listUsable()).thenReturn(List.of(bd));
    when(inviters.listByIds(any())).thenReturn(List.of(bd));
    when(creators.listAll()).thenReturn(List.of(new KolRefDTO(11L, "K1", "Alice", true, 9L)));
    when(orders.rankFacts(any(), eq(RankDimension.INVITER), eq(FROM), any()))
        .thenReturn(List.of(person(9, 1)));
    when(current.effectivePermissions(account)).thenReturn(List.of("commission:view"));
    var until = new StatsPeriod(DAY, DAY).until();
    when(orders.inviterCommissionExpenses(any(), eq(FROM), eq(until)))
        .thenReturn(List.of(new OrderStatsApi.InviterExpense(9L, new BigDecimal("25.10"))));
    when(prepays.paidByApplicant(any(), any(), eq(FROM), eq(until)))
        .thenReturn(Map.of(9L, new BigDecimal("75.00")));

    for (var scopedFilter :
        List.of(
            new FilterDTO(DAY, DAY, 1L, null, null, null),
            new FilterDTO(DAY, DAY, null, null, null, null, null, null, "Source"))) {
      var result = service.query(Board.INVITER, scopedFilter, null, 1, 20, null, null);
      assertThat(result.ranking().items())
          .isNotEmpty()
          .allSatisfy(
              row -> {
                assertThat(row.prepayExpense()).isNull();
                assertThat(row.totalExpense()).isNull();
              });
      // Without an unavailable entry the frontend renders its dash fallback rather than pending
      // text.
      assertThat(result.unavailable())
          .noneMatch(
              field ->
                  field.field().equals("prepayExpense") || field.field().equals("totalExpense"));
    }
    org.mockito.Mockito.verify(prepays, org.mockito.Mockito.never())
        .paidByApplicant(any(), any(), any(), any());

    // Unfiltered scope keeps totalExpense = paid commission + applicant prepayments (25.10 +
    // 75.00).
    var unfiltered = service.query(Board.INVITER, FILTER, null, 1, 20, null, null);
    assertThat(unfiltered.ranking().items())
        .isNotEmpty()
        .allSatisfy(
            row -> {
              assertThat(row.prepayExpense()).isEqualByComparingTo("75.00");
              assertThat(row.totalExpense()).isEqualByComparingTo("100.10");
            });
  }

  @Test
  void creatorCardsUsePeriodStatusAndOnlyExposeAuthorizedCommission() {
    var until = new StatsPeriod(DAY, DAY).until();
    when(current.effectivePermissions(account)).thenReturn(List.of("commission:view"));
    when(creators.listAll())
        .thenReturn(
            List.of(
                new KolRefDTO(11L, "K1", "Alice", false, 9L),
                new KolRefDTO(12L, "K2", "Bettina", true, null)));
    when(creators.countEnabledDuring(40L, List.of(11L, 12L), FROM, until)).thenReturn(1L);
    when(orders.rankFacts(any(), any(), any(), any())).thenReturn(List.of(person(11, 1)));
    when(orders.creatorSpuCount(any(), eq(FROM), eq(until))).thenReturn(7L);
    when(orders.creatorCommission(any(), eq(FROM), eq(until)))
        .thenReturn(
            new OrderStatsApi.CreatorCommissionDTO(new BigDecimal("8"), new BigDecimal("2")));

    when(orders.creatorRankingCommissions(any(), eq(FROM), eq(until)))
        .thenReturn(
            List.of(
                new OrderStatsApi.CreatorRankingCommission(
                    11L, new BigDecimal("3"), new BigDecimal("8"))));
    when(orders.creatorRankingCommissions(any(), org.mockito.ArgumentMatchers.isNull(), any()))
        .thenReturn(
            List.of(
                new OrderStatsApi.CreatorRankingCommission(
                    11L, new BigDecimal("3"), new BigDecimal("18"))));
    when(orders.creatorCommissionExpenses(any(), eq(FROM), eq(until)))
        .thenReturn(List.of(new OrderStatsApi.CreatorCommissionExpense(11L, new BigDecimal("5"))));

    var result = service.query(Board.CREATOR, FILTER, null, 1, 20, null, null);
    var cards = result.summary().creatorCards();
    assertThat(result.ranking().items())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.creatorMoney().estimatedCommission()).isEqualByComparingTo("8");
              assertThat(row.creatorMoney().commissionExpense()).isEqualByComparingTo("5");
              assertThat(row.creatorMoney().cumulativeCommission()).isEqualByComparingTo("18");
            });
    assertThat(cards.periodEffectiveCount()).isEqualTo(1L);
    assertThat(cards.relationshipCount()).isEqualTo(1);
    assertThat(cards.spuCount()).isEqualTo(7);
    assertThat(cards.commissionBeforeClawback()).isEqualByComparingTo("10");
    assertThat(cards.totalCommission()).isEqualByComparingTo("8");
  }

  @Test
  void creatorCommissionColumnsUseTheSameFiltersForOrdersAndHistoricalPaymentAllocations() {
    var until = new StatsPeriod(DAY, DAY).until();
    when(current.effectivePermissions(account)).thenReturn(List.of("commission:view"));
    when(account.ownScope()).thenReturn(true);
    when(orders.rankFacts(any(), any(), any(), any())).thenReturn(List.of(person(11, 1)));
    var filters = new FilterDTO(DAY, DAY, 1L, 11L, 9L, null, null, null, "source", true);
    var expected =
        new OrderStatsApi.ScopeDTO(40L, 9L, 1L, 11L, 9L, null, List.of(11L), null, "source", true);
    when(orders.creatorCommissionExpenses(eq(expected), eq(FROM), eq(until)))
        .thenReturn(List.of(new OrderStatsApi.CreatorCommissionExpense(11L, new BigDecimal("5"))));

    var result = service.query(Board.CREATOR, filters, null, 1, 20, null, null);

    org.mockito.Mockito.verify(orders).creatorRankingCommissions(eq(expected), eq(FROM), eq(until));
    org.mockito.Mockito.verify(orders)
        .creatorRankingCommissions(eq(expected), org.mockito.ArgumentMatchers.isNull(), any());
    assertThat(result.ranking().items())
        .singleElement()
        .satisfies(
            row -> assertThat(row.creatorMoney().commissionExpense()).isEqualByComparingTo("5"));
  }

  @Test
  void incomeFiltersByEmailAndStatusAndIncludesCreatorsWithOnlyPrepay() {
    var until = new StatsPeriod(DAY, DAY).until();
    when(current.effectivePermissions(account)).thenReturn(List.of("commission:view"));
    when(creators.listAll())
        .thenReturn(
            List.of(
                new KolRefDTO(11L, "K1", "Promoting", true, 9L),
                new KolRefDTO(12L, "K2", "Invalid", false, 9L),
                new KolRefDTO(13L, "K3", "Prepay only", true, 9L)));
    when(creators.findIdsByKeyword("creator@example.test")).thenReturn(List.of(11L, 12L, 13L));
    when(ownership.createdBetween(any(), any()))
        .thenReturn(
            List.of(
                new KolOwnershipDTO(11L, 9L, FROM.minusSeconds(200), FROM),
                new KolOwnershipDTO(11L, 10L, FROM, null),
                new KolOwnershipDTO(12L, 9L, FROM.minusSeconds(100), null),
                new KolOwnershipDTO(13L, 9L, FROM.minusSeconds(100), null)));
    when(creators.analyticsProfiles(any(), any()))
        .thenReturn(
            Map.of(
                11L, new KolApi.AnalyticsProfileDTO(List.of(), null, "PROMOTING"),
                12L, new KolApi.AnalyticsProfileDTO(List.of(), null, "INVALID"),
                13L, new KolApi.AnalyticsProfileDTO(List.of(), null, "PROMOTING")));
    when(orders.rankFacts(any(), any(), any(), any()))
        .thenReturn(List.of(person(11, 1), person(12, 1)));
    when(prepays.paidByCreator(List.of(11L, 13L), FROM, until))
        .thenReturn(Map.of(13L, new BigDecimal("200")));
    when(orders.creatorCommission(any(), eq(FROM), eq(until)))
        .thenReturn(
            new OrderStatsApi.CreatorCommissionDTO(new BigDecimal("1200"), new BigDecimal("50")));
    when(orders.creatorRankingCommissions(any(), eq(FROM), eq(until)))
        .thenReturn(
            List.of(
                new OrderStatsApi.CreatorRankingCommission(
                    11L, new BigDecimal("1000"), new BigDecimal("1200"))));
    var filters = new FilterDTO(DAY, DAY, null, null, null, null, "creator@example.test");

    var income = service.income(filters, CreatorStatus.PROMOTING, 1, 20, null, null);

    var cards = income.summary().creatorCards();
    assertThat(cards.relationshipCount()).isEqualTo(2);
    assertThat(cards.totalCommission()).isEqualByComparingTo("1200");
    assertThat(cards.commissionBeforeClawback()).isEqualByComparingTo("1250");
    assertThat(cards.commissionClawback()).isEqualByComparingTo("50");
    assertThat(income.ranking().items())
        .filteredOn(row -> row.id().equals("11"))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.creatorMoney().estimatedCommission()).isEqualByComparingTo("1200");
              assertThat(row.creatorMoney().cumulativeCommission()).isNull();
              assertThat(row.creatorMoney().commissionExpense()).isNull();
            });
    assertThat(income.summary().sellingCount()).isEqualTo(1L);
    assertThat(income.ranking().items()).extracting(Row::id).containsExactlyInAnyOrder("11", "13");
    assertThat(income.ranking().items())
        .filteredOn(row -> row.id().equals("13"))
        .singleElement()
        .satisfies(row -> assertThat(row.creatorMoney().paidPrepay()).isEqualByComparingTo("200"));
    org.mockito.Mockito.verify(orders)
        .totals(
            org.mockito.ArgumentMatchers.argThat(
                scope ->
                    scope.matchedKolIds().size() == 2
                        && scope.matchedKolIds().containsAll(List.of(11L, 13L))),
            eq(FROM),
            eq(until));

    var shop =
        service.income(
            new FilterDTO(DAY, DAY, 1L, null, null, null),
            CreatorStatus.PROMOTING,
            1,
            20,
            null,
            null);
    assertThat(shop.summary().creatorCards().totalCommission()).isEqualByComparingTo("1200");
    assertThat(shop.ranking().items())
        .singleElement()
        .satisfies(
            row ->
                assertThat(row.creatorMoney().estimatedCommission()).isEqualByComparingTo("1200"));
  }

  @Test
  void creatorIncomeReturnsCurrentWithdrawableBalanceWithZeroDefault() {
    incomeFixture();
    when(balances.withdrawableByCreator(any())).thenReturn(Map.of(11L, new BigDecimal("1280.5")));

    var result = service.income(FILTER, null, 1, 20, null, null);

    assertThat(result.ranking().items())
        .filteredOn(row -> row.id().equals("11"))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.creatorMoney()).isNotNull();
              assertThat(row.creatorMoney().withdrawableAmount()).isEqualByComparingTo("1280.50");
              assertThat(row.creatorMoney().withdrawableAmount().scale()).isEqualTo(2);
            });
    assertThat(result.ranking().items())
        .filteredOn(row -> row.id().equals("12"))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.creatorMoney()).isNotNull();
              assertThat(row.creatorMoney().withdrawableAmount()).isEqualByComparingTo("0.00");
              assertThat(row.creatorMoney().withdrawableAmount().scale()).isEqualTo(2);
            });
    verify(balances)
        .withdrawableByCreator(
            org.mockito.ArgumentMatchers.argThat(
                ids -> ids.size() == 2 && ids.containsAll(List.of(11L, 12L))));
  }

  @Test
  void creatorIncomeWithdrawableBalanceIgnoresSelectedDateRange() {
    incomeFixture();
    when(balances.withdrawableByCreator(any())).thenReturn(Map.of(11L, new BigDecimal("1280.50")));

    var day = service.income(FILTER, null, 1, 20, null, null);
    var month =
        service.income(
            new FilterDTO(DAY.minusDays(29), DAY, null, null, null, null), null, 1, 20, null, null);

    assertThat(day.ranking().items())
        .filteredOn(row -> row.id().equals("11"))
        .singleElement()
        .satisfies(
            row ->
                assertThat(row.creatorMoney().withdrawableAmount())
                    .isEqualByComparingTo("1280.50"));
    assertThat(month.ranking().items())
        .filteredOn(row -> row.id().equals("11"))
        .singleElement()
        .satisfies(
            row ->
                assertThat(row.creatorMoney().withdrawableAmount())
                    .isEqualByComparingTo("1280.50"));
    verify(balances, org.mockito.Mockito.times(2)).withdrawableByCreator(any());
  }

  @Test
  void creatorIncomeWithdrawableBalanceIgnoresShopFilterWhilePaidPrepayStaysNull() {
    incomeFixture();
    when(balances.withdrawableByCreator(any())).thenReturn(Map.of(11L, new BigDecimal("1280.50")));

    var result =
        service.income(new FilterDTO(DAY, DAY, 1L, null, null, null), null, 1, 20, null, null);

    assertThat(result.ranking().items())
        .filteredOn(row -> row.id().equals("11"))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.creatorMoney().paidPrepay()).isNull();
              assertThat(row.creatorMoney().withdrawableAmount()).isEqualByComparingTo("1280.50");
              assertThat(row.creatorMoney().withdrawableAmount().scale()).isEqualTo(2);
            });
  }

  @Test
  void creatorIncomeHidesWithdrawableBalanceWithoutCommissionPermission() {
    when(current.effectivePermissions(account)).thenReturn(List.of());
    when(ownership.createdBetween(any(), any())).thenReturn(List.of());
    when(orders.rankFacts(any(), any(), any(), any())).thenReturn(List.of(person(11, 1)));

    var result = service.income(FILTER, null, 1, 20, null, null);

    assertThat(result.ranking().items())
        .singleElement()
        .satisfies(row -> assertThat(row.creatorMoney()).isNull());
    assertThat(result.unavailable())
        .contains(
            new StatsOverviewService.UnavailableDTO("withdrawableAmount", "COMMISSION_FORBIDDEN"));
    verifyNoInteractions(balances);
  }

  @Test
  void kolRankingDoesNotQueryOrExposeWithdrawableBalance() {
    when(current.effectivePermissions(account)).thenReturn(List.of("commission:view"));
    when(orders.rankFacts(any(), any(), any(), any())).thenReturn(List.of(person(11, 1)));

    var result = service.query(Board.CREATOR, FILTER, null, 1, 20, null, null);

    assertThat(result.ranking().items())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.creatorMoney()).isNotNull();
              assertThat(row.creatorMoney().withdrawableAmount()).isNull();
            });
    verifyNoInteractions(balances);
  }

  private void incomeFixture() {
    when(current.effectivePermissions(account)).thenReturn(List.of("commission:view"));
    when(creators.listAll())
        .thenReturn(
            List.of(
                new KolRefDTO(11L, "K1", "Alice", true, 9L),
                new KolRefDTO(12L, "K2", "Bettina", true, 9L)));
    when(creators.analyticsProfiles(any(), any()))
        .thenReturn(
            Map.of(
                11L,
                new KolApi.AnalyticsProfileDTO(List.of(), "TikTok", "PROMOTING"),
                12L,
                new KolApi.AnalyticsProfileDTO(List.of(), "TikTok", "PROMOTING")));
    when(ownership.createdBetween(any(), any())).thenReturn(List.of());
    when(orders.rankFacts(any(), any(), any(), any()))
        .thenReturn(List.of(person(11, 2), person(12, 1)));
    when(orders.creatorRankingCommissions(any(), any(), any()))
        .thenReturn(
            List.of(
                new OrderStatsApi.CreatorRankingCommission(
                    11L, new BigDecimal("12"), new BigDecimal("60"))));
    when(orders.creatorCommissionExpenses(any(), any(), any())).thenReturn(List.of());
    when(prepays.paidByCreator(any(), any(), any())).thenReturn(Map.of());
  }

  @Test
  void putsEarlierAchievementFirstInEitherDirection() {
    when(orders.rankFacts(any(), any(), any(), any()))
        .thenReturn(
            List.of(
                new RankFactsDTO(
                    11L, 1, 1, 0, 0, 0, ZERO, ZERO, ZERO, 0, FROM.plusSeconds(1), null, 0),
                new RankFactsDTO(12L, 1, 1, 0, 0, 0, ZERO, ZERO, ZERO, 0, FROM, null, 0)));
    var restricted = service.query(Board.CREATOR, FILTER, null, 1, 20, "commissionRate", "desc");
    assertThat(restricted.unavailable())
        .contains(
            new StatsOverviewService.UnavailableDTO("commissionRate", "COMMISSION_FORBIDDEN"));
    org.mockito.Mockito.verify(creators, org.mockito.Mockito.never()).listRatesByIds(any());
    assertThat(restricted.summary().creatorCards().totalCommission()).isNull();
    assertThat(restricted.ranking().items())
        .allSatisfy(row -> assertThat(row.creatorMoney()).isNull());
    org.mockito.Mockito.verify(orders, org.mockito.Mockito.never())
        .creatorCommissionExpenses(any(), any(), any());
    org.mockito.Mockito.verify(orders, org.mockito.Mockito.never())
        .creatorCommission(any(), any(), any());
    for (String direction : List.of("asc", "desc")) {
      assertThat(
              service
                  .query(Board.CREATOR, FILTER, null, 1, 20, "netSalesAmount", direction)
                  .ranking()
                  .items())
          .extracting(Row::id)
          .containsExactly("12", "11");
    }
  }

  @Test
  void ranksCrossShopProductsByGrossSalesEvenWhenNetSalesAreLower() {
    var a = product(null, "product:50", 3, 200, 30);
    var b = product(1L, "product:51", 1, 190, 0);
    var directOnly = product(1L, "product:52", 0, 0, 0);
    var total = product(null, null, 4, 390, 30);
    when(orders.productFacts(any(), any(), any(), any()))
        .thenReturn(List.of(total, a, b, directOnly));

    var result = service.query(Board.PRODUCT, FILTER, null, 1, 20, null, null);
    assertThat(result.sortBy()).isEqualTo("salesAmount");
    assertThat(result.summary().sellingCount()).isEqualTo(2);
    assertThat(result.ranking().items()).extracting(Row::rank).containsExactly(1, 2, null);
    assertThat(result.ranking().items().getFirst().metrics().netSalesAmount())
        .isEqualByComparingTo("170");
    assertThat(
            service
                .query(Board.PRODUCT, FILTER, null, 1, 20, "netSalesAmount", "desc")
                .ranking()
                .items())
        .extracting(Row::rank)
        .containsExactly(2, 1, null);
  }

  private static ProductFactsDTO product(Long shop, String spu, long orders, int amount) {
    return product(shop, spu, orders, amount, 0);
  }

  private static ProductFactsDTO product(
      Long shop, String spu, long orders, int amount, int refund) {
    return new ProductFactsDTO(
        shop,
        spu,
        spu,
        spu == null ? null : 50L,
        orders,
        orders,
        1,
        BigDecimal.valueOf(amount),
        BigDecimal.valueOf(refund),
        ZERO,
        1,
        1,
        FROM,
        null,
        FROM,
        spu == null ? null : "source-50");
  }

  private static RankFactsDTO person(long id, long paid) {
    return new RankFactsDTO(
        id, paid, paid, 1, 1, 1, BigDecimal.valueOf(paid), ZERO, ZERO, 0, FROM, null, 1);
  }
}
