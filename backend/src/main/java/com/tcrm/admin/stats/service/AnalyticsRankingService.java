package com.tcrm.admin.stats.service;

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
import com.tcrm.admin.product.api.ProductAccessApi.RankingInventory;
import com.tcrm.admin.product.api.ProductAccessApi.RankingInventoryScope;
import com.tcrm.admin.product.api.ShopAccessApi;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.PageResult;
import com.tcrm.admin.stats.service.StatsOverviewService.ChangesDTO;
import com.tcrm.admin.stats.service.StatsOverviewService.FilterDTO;
import com.tcrm.admin.stats.service.StatsOverviewService.MetaDTO;
import com.tcrm.admin.stats.service.StatsOverviewService.MetricsDTO;
import com.tcrm.admin.stats.service.StatsOverviewService.UnavailableDTO;
import com.tcrm.admin.system.api.BdUserApi;
import com.tcrm.admin.system.api.BdUserDTO;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AnalyticsRankingService {
  private static final String NET = "netSalesAmount";
  private final StatsOverviewService overview;
  private final OrderStatsApi orders;
  private final ShopAccessApi shops;
  private final ProductAccessApi catalog;
  private final KolApi creators;
  private final BdUserApi inviters;
  private final KolOwnershipApi ownership;
  private final CreatorPrepayApi prepays;
  private final CreatorBalanceApi balances;

  public AnalyticsRankingService(
      StatsOverviewService overview,
      OrderStatsApi orders,
      ShopAccessApi shops,
      ProductAccessApi catalog,
      KolApi creators,
      BdUserApi inviters,
      KolOwnershipApi ownership,
      CreatorPrepayApi prepays,
      CreatorBalanceApi balances) {
    this.overview = overview;
    this.orders = orders;
    this.shops = shops;
    this.catalog = catalog;
    this.creators = creators;
    this.inviters = inviters;
    this.ownership = ownership;
    this.prepays = prepays;
    this.balances = balances;
  }

  public enum Board {
    PRODUCT,
    CREATOR,
    INVITER
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Result query(
      Board board,
      FilterDTO filters,
      String keyword,
      Integer page,
      Integer size,
      String sortBy,
      String direction) {
    return query(board, filters, keyword, page, size, sortBy, direction, null);
  }

  public enum CreatorStatus {
    PROMOTING,
    INVALID
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Result income(
      FilterDTO filters,
      CreatorStatus status,
      Integer page,
      Integer size,
      String sortBy,
      String direction) {
    return query(
        Board.CREATOR, filters, null, page, size, sortBy, direction, new IncomeFilter(status));
  }

  private record IncomeFilter(CreatorStatus status) {}

  private Result query(
      Board board,
      FilterDTO filters,
      String keyword,
      Integer page,
      Integer size,
      String sortBy,
      String direction,
      IncomeFilter income) {
    var sorting = StatsRanking.resolve(page, size, direction);
    String key = sortBy == null ? (board == Board.PRODUCT ? "salesAmount" : NET) : sortBy;
    var comparator = comparator(board, sorting, key);
    var scope = overview.resolve(filters, income != null);
    String productKeyword = scope.scope().productKeyword();
    var data =
        board == Board.PRODUCT
            ? products(scope, productKeyword == null ? keyword : productKeyword)
            : people(board, scope, keyword, income);
    var candidates = data.rows();
    if (board == Board.PRODUCT) {
      // Product rows already have their business rank in descending sales order.
      candidates = candidates.stream().limit(100).toList();
    } else if (board == Board.CREATOR && income == null) {
      candidates = candidates.stream().sorted(comparator).limit(100).toList();
    }
    var ranking = sorting.slice(candidates, comparator);
    if (board == Board.CREATOR && overview.canViewCommission() && !ranking.items().isEmpty()) {
      ranking = withCreatorCommissions(ranking, scope, income != null);
    }
    return new Result(
        data.meta(),
        data.summary(),
        data.previous(),
        data.change(),
        ranking,
        data.unavailable(),
        key,
        sorting.descending() ? "desc" : "asc",
        productKeyword == null ? keyword : productKeyword);
  }

  private PageResult<Row> withCreatorCommissions(
      PageResult<Row> page, StatsOverviewService.ResolvedFilter filter, boolean income) {
    var scope = filter.scope();
    var ids = page.items().stream().map(Row::entityId).toList();
    var withdrawable = income ? balances.withdrawableByCreator(ids) : Map.<Long, BigDecimal>of();
    var periodScope =
        new ScopeDTO(
            scope.tenantId(),
            scope.ownerId(),
            scope.shopId(),
            scope.kolId(),
            scope.inviterId(),
            scope.visibleShopIds(),
            ids,
            scope.matchedInviterIds(),
            scope.productKeyword(),
            scope.affiliateOnly());
    var period = filter.period();
    var prepayIds =
        income && scope.shopId() == null
            ? scope.ownerId() == null
                ? ids
                : creators.listByBdUserId(scope.ownerId()).stream()
                    .map(KolRefDTO::id)
                    .filter(ids::contains)
                    .toList()
            : List.<Long>of();
    var paidPrepays =
        prepayIds.isEmpty()
            ? Map.<Long, BigDecimal>of()
            : prepays.paidByCreator(prepayIds, period.from(), period.until());
    var estimated =
        orders.creatorRankingCommissions(periodScope, period.from(), period.until()).stream()
            .collect(
                Collectors.toMap(
                    OrderStatsApi.CreatorRankingCommission::creatorId,
                    OrderStatsApi.CreatorRankingCommission::total));
    var cumulative =
        income
            ? Map.<Long, BigDecimal>of()
            : orders.creatorRankingCommissions(periodScope, null, Instant.now()).stream()
                .collect(
                    Collectors.toMap(
                        OrderStatsApi.CreatorRankingCommission::creatorId,
                        OrderStatsApi.CreatorRankingCommission::total));
    var expenses =
        income
            ? Map.<Long, BigDecimal>of()
            : orders.creatorCommissionExpenses(periodScope, period.from(), period.until()).stream()
                .collect(
                    Collectors.toMap(
                        OrderStatsApi.CreatorCommissionExpense::creatorId,
                        OrderStatsApi.CreatorCommissionExpense::amount));
    var rows =
        page.items().stream()
            .map(
                row -> {
                  var id = row.entityId();
                  return row.withCreatorMoney(
                      new CreatorMoney(
                          estimated.get(id),
                          income ? null : expenses.getOrDefault(id, BigDecimal.ZERO),
                          cumulative.get(id),
                          prepayIds.contains(id)
                              ? paidPrepays.getOrDefault(id, BigDecimal.ZERO.setScale(2))
                              : null,
                          income
                              ? withdrawable
                                  .getOrDefault(id, BigDecimal.ZERO.setScale(2))
                                  .setScale(2, RoundingMode.HALF_UP)
                              : null));
                })
            .toList();
    return new PageResult<>(rows, page.total(), page.page(), page.size());
  }

  @Transactional(readOnly = true)
  public Options incomeOptions() {
    return new Options(shopOptions(), List.of(), List.of());
  }

  private List<Option> shopOptions() {
    return shops.listShops().stream()
        .filter(shop -> shop.includesSales())
        .map(s -> new Option(s.id(), s.name(), s.shopCode()))
        .toList();
  }

  @Transactional(readOnly = true)
  public Options options() {
    var scope = overview.resolve(new FilterDTO(null, null, null, null, null, null)).scope();
    var kol =
        scope.ownerId() == null ? creators.listAll() : creators.listByBdUserId(scope.ownerId());
    var bd =
        scope.ownerId() == null
            ? inviters.listUsable()
            : inviters.listByIds(List.of(scope.ownerId()));
    return new Options(
        shopOptions(),
        kol.stream().map(k -> new Option(k.id(), k.name(), k.kolCode())).toList(),
        bd.stream().map(b -> new Option(b.id(), display(b), null)).toList());
  }

  private Data products(StatsOverviewService.ResolvedFilter filter, String keyword) {
    var period = filter.period();
    var prior = period.previous();
    var shopNames =
        shops.listShops().stream()
            .filter(shop -> shop.includesSales())
            .collect(Collectors.toMap(s -> s.id(), s -> s.name()));
    var original = filter.scope();
    var scope =
        new ScopeDTO(
            original.tenantId(),
            original.ownerId(),
            original.shopId(),
            original.kolId(),
            null,
            List.copyOf(shopNames.keySet()),
            original.matchedKolIds(),
            original.matchedInviterIds());
    var current = orders.productFacts(scope, keyword, period.from(), period.until());
    var previous =
        prior == null
            ? List.<ProductFactsDTO>of()
            : orders.productFacts(scope, keyword, prior.from(), prior.until());
    var totals = current.stream().filter(p -> p.spu() == null).findFirst().orElseThrow();
    var products =
        catalog
            .listProducts(
                current.stream()
                    .map(ProductFactsDTO::productId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList())
            .stream()
            .collect(Collectors.toMap(ProductRefDTO::id, Function.identity()));
    var inventory =
        catalog.rankingInventory(
            new RankingInventoryScope(
                scope.tenantId(),
                scope.visibleShopIds().stream()
                    .filter(id -> scope.shopId() == null || scope.shopId().equals(id))
                    .toList(),
                scope.ownerId(),
                scope.kolId() == null ? scope.matchedKolIds() : List.of(scope.kolId()),
                scope.matchedInviterIds(),
                keyword,
                products.keySet()));
    long totalSpuCount =
        inventory.stream()
            .filter(row -> row.productId() == null)
            .mapToLong(RankingInventory::totalSpuCount)
            .findFirst()
            .orElse(0L);
    var availability =
        inventory.stream()
            .filter(row -> row.productId() != null)
            .collect(Collectors.toMap(RankingInventory::productId, Function.identity()));
    var now = productRows(current, shopNames, products);
    var before = productRows(previous, shopNames, Map.of());
    var rows = new ArrayList<Row>();
    int rank = 0;
    for (var row : now) {
      var counts = row.entityId() == null ? null : availability.get(row.entityId());
      Integer businessRank = row.metrics().paidOrderCount() > 0 ? ++rank : null;
      rows.add(row.withProductCounts(businessRank, counts));
    }
    var metrics = StatsOverviewService.metrics(productTotals(totals));
    var priorMetrics =
        prior == null
            ? null
            : previous.stream()
                .filter(p -> p.spu() == null)
                .findFirst()
                .map(p -> StatsOverviewService.metrics(productTotals(p)))
                .orElseThrow();
    var meta =
        new MetaDTO(
            period,
            prior,
            StatsPeriod.ZONE.getId(),
            filter.filters(),
            filter.dataScope(),
            totals.updatedAt());
    return new Data(
        meta,
        new Summary(
            metrics, sellingProducts(now), null, null, null, null, null, null, totalSpuCount),
        prior == null
            ? null
            : new Summary(priorMetrics, sellingProducts(before), null, null, null, null),
        prior == null ? null : StatsOverviewService.changes(metrics, priorMetrics),
        rows,
        List.of(new UnavailableDTO("refundUnits", "REFUND_QUANTITY_PENDING")));
  }

  private static List<Row> productRows(
      List<ProductFactsDTO> facts, Map<Long, String> shops, Map<Long, ProductRefDTO> products) {
    return facts.stream()
        .filter(p -> p.spu() != null)
        .map(
            p -> {
              var product = p.productId() == null ? null : products.get(p.productId());
              return new Row(
                  p.spu(),
                  product == null ? p.name() : product.name(),
                  p.spu(),
                  p.shopId() == null ? null : shops.get(p.shopId()),
                  null,
                  null,
                  p.productId(),
                  p.shopId(),
                  null,
                  null,
                  null,
                  p.kolCount(),
                  null,
                  p.lastPaidAt(),
                  p.lastRefundedAt(),
                  StatsOverviewService.metrics(productTotals(p)),
                  product == null ? null : product.imageUrl(),
                  p.spuId(),
                  null,
                  null,
                  null,
                  null);
            })
        .sorted(comparator(Board.PRODUCT, new StatsRanking(1, 20, true), "salesAmount"))
        .toList();
  }

  private static TotalsDTO productTotals(ProductFactsDTO fact) {
    return new TotalsDTO(
        fact.paidOrders(),
        fact.units(),
        fact.sales(),
        fact.cohortRefunds(),
        fact.completedRefunds(),
        fact.cohortRefundedOrders(),
        fact.updatedAt());
  }

  private Data people(
      Board board,
      StatsOverviewService.ResolvedFilter filter,
      String keyword,
      IncomeFilter income) {
    var scope = filter.scope();
    var period = filter.period();
    var prior = period.previous();
    var dimension = board == Board.CREATOR ? RankDimension.KOL : RankDimension.INVITER;
    var now = orders.rankFacts(scope, dimension, period.from(), period.until());
    var before =
        prior == null
            ? List.<RankFactsDTO>of()
            : orders.rankFacts(scope, dimension, prior.from(), prior.until());
    var ids = new java.util.HashSet<Long>();
    now.forEach(r -> ids.add(r.entityId()));
    before.forEach(r -> ids.add(r.entityId()));
    var directory =
        (scope.ownerId() == null ? creators.listAll() : creators.listByBdUserId(scope.ownerId()))
            .stream()
                .filter(
                    k -> scope.matchedKolIds() == null || scope.matchedKolIds().contains(k.id()))
                .toList();
    var kolIds = board == Board.CREATOR ? ids : List.<Long>of();
    var kols =
        creators.listByIdsIncludingDeleted(kolIds).stream()
            .collect(Collectors.toMap(k -> k.id(), Function.identity()));
    directory.forEach(k -> kols.put(k.id(), k));
    var firstInvitations =
        board == Board.INVITER ? firstInvitations(scope) : List.<KolOwnershipDTO>of();
    var invited =
        firstInvitations.stream()
            .collect(Collectors.groupingBy(KolOwnershipDTO::bdUserId, Collectors.counting()));
    var ownerIds = new java.util.HashSet<Long>();
    kols.values().stream().map(k -> k.bdUserId()).filter(Objects::nonNull).forEach(ownerIds::add);
    if (board == Board.INVITER) {
      ownerIds.addAll(ids);
      if (scope.ownerId() != null) {
        ownerIds.add(scope.ownerId());
      } else {
        inviters.listUsable().forEach(b -> ownerIds.add(b.id()));
        ownerIds.addAll(invited.keySet());
      }
    }
    ownerIds.remove(0L);
    var bd =
        inviters.listByIds(ownerIds).stream()
            .collect(Collectors.toMap(BdUserDTO::id, Function.identity()));
    var profiles =
        board == Board.CREATOR
            ? creators.analyticsProfiles(kols.keySet(), bd)
            : Map.<Long, KolApi.AnalyticsProfileDTO>of();
    var rates = new HashMap<Long, BigDecimal>();
    boolean commissionVisible = board == Board.CREATOR && overview.canViewCommission();
    if (commissionVisible) {
      var allowed = directory.stream().map(k -> k.id()).toList();
      for (var rate : creators.listRatesByIds(allowed)) {
        if (rate.rateText() != null) {
          rates.put(rate.kolId(), new BigDecimal(rate.rateText()));
        }
      }
    }
    var effective = new HashMap<Long, Long>();
    directory.stream()
        .filter(k -> k.enabled() && k.bdUserId() != null)
        .filter(k -> scope.kolId() == null || scope.kolId().equals(k.id()))
        .forEach(k -> effective.merge(k.bdUserId(), 1L, Long::sum));
    var identities = new HashMap<Long, Identity>();
    if (board == Board.CREATOR) {
      kols.forEach(
          (id, k) -> {
            var profile = profiles.get(id);
            identities.put(
                id,
                new Identity(
                    k.name(),
                    k.kolCode(),
                    bd.containsKey(k.bdUserId()) ? display(bd.get(k.bdUserId())) : null,
                    k.enabled(),
                    profile == null ? null : profile.handles(),
                    null,
                    null,
                    profile == null ? null : profile.primaryPlatform(),
                    rates.get(id),
                    profile == null ? null : profile.relationStatus()));
          });
    } else {
      bd.forEach(
          (id, b) ->
              identities.put(
                  id,
                  new Identity(
                      display(b),
                      b.username(),
                      null,
                      b.enabled(),
                      null,
                      invited.getOrDefault(id, 0L),
                      effective.getOrDefault(id, 0L),
                      null,
                      null,
                      null)));
    }
    var matched =
        identities.entrySet().stream()
            .filter(
                e ->
                    board == Board.CREATOR
                        ? (scope.kolId() == null || scope.kolId().equals(e.getKey()))
                            && (scope.inviterId() == null
                                || (kols.containsKey(e.getKey())
                                    && scope.inviterId().equals(kols.get(e.getKey()).bdUserId()))
                                || ids.contains(e.getKey()))
                        : (scope.inviterId() == null || scope.inviterId().equals(e.getKey()))
                            && (scope.matchedInviterIds() == null
                                || scope.matchedInviterIds().contains(e.getKey()))
                            && (scope.matchedKolIds() == null
                                || ids.contains(e.getKey())
                                || invited.containsKey(e.getKey())
                                || effective.containsKey(e.getKey())))
            .filter(e -> matches(e.getValue(), keyword))
            .filter(
                e ->
                    income == null
                        || income.status() == null
                        || income.status().name().equals(e.getValue().relationStatus()))
            .map(Map.Entry::getKey)
            .toList();
    boolean search =
        (keyword != null && !keyword.isBlank()) || (income != null && income.status() != null);
    var scoped =
        search
            ? new ScopeDTO(
                scope.tenantId(),
                scope.ownerId(),
                scope.shopId(),
                scope.kolId(),
                scope.inviterId(),
                scope.visibleShopIds(),
                board == Board.CREATOR ? matched : scope.matchedKolIds(),
                board == Board.INVITER ? matched : scope.matchedInviterIds(),
                scope.productKeyword(),
                scope.affiliateOnly())
            : scope;
    var total =
        overview.overview(
            new StatsOverviewService.ResolvedFilter(
                scoped, period, filter.filters(), filter.dataScope()));
    var matchedIds = new java.util.HashSet<>(matched);
    var prepayEligibleCreators =
        income != null && commissionVisible && scope.shopId() == null
            ? directory.stream().map(KolRefDTO::id).filter(matchedIds::contains).toList()
            : List.<Long>of();
    var rankedFacts = now;
    if (board == Board.INVITER && scope.productKeyword() == null) {
      rankedFacts = withInactivePeriods(now, matched);
    } else if (!prepayEligibleCreators.isEmpty()) {
      var periodPrepays =
          prepays.paidByCreator(prepayEligibleCreators, period.from(), period.until());
      rankedFacts = withInactivePeriods(now, List.copyOf(periodPrepays.keySet()));
    }
    var rows = peopleRows(rankedFacts, identities, matched, search);
    var previous = peopleRows(before, identities, matched, search);
    long active =
        board == Board.CREATOR
            ? directory.stream()
                .filter(k -> k.enabled() && matchedIds.contains(k.id()))
                .filter(
                    k ->
                        scope.matchedInviterIds() == null
                            || (k.bdUserId() != null
                                && scope.matchedInviterIds().contains(k.bdUserId())))
                .count()
            : bd.values().stream().filter(b -> b.usable() && matchedIds.contains(b.id())).count();
    Long invitedCount =
        board == Board.INVITER
            ? matched.stream().mapToLong(invitedId -> invited.getOrDefault(invitedId, 0L)).sum()
            : null;
    Long effectiveCount =
        board == Board.INVITER
            ? matched.stream().mapToLong(invitedId -> effective.getOrDefault(invitedId, 0L)).sum()
            : null;
    Long sellingCreators =
        board == Board.INVITER
            ? orders.sellingCreators(scoped, period.from(), period.until())
            : null;
    var creatorCards =
        board == Board.CREATOR
            ? creatorCards(scoped, period, directory, matchedIds, commissionVisible, income != null)
            : null;
    InviterCards inviterCards = null;
    boolean canSeeInviterCommission = board == Board.INVITER && overview.canViewCommission();
    if (board == Board.INVITER) {
      var top =
          orders.bestCreators(scoped, period.from(), period.until()).stream()
              .collect(
                  Collectors.toMap(OrderStatsApi.BestCreatorDTO::inviterId, Function.identity()));
      var names =
          creators
              .listByIdsIncludingDeleted(
                  top.values().stream()
                      .map(OrderStatsApi.BestCreatorDTO::creatorId)
                      .distinct()
                      .toList())
              .stream()
              .collect(Collectors.toMap(KolRefDTO::id, Function.identity()));
      var commissions =
          canSeeInviterCommission
              ? orders.inviterCommissions(scoped, period.from(), period.until()).stream()
                  .collect(
                      Collectors.toMap(
                          OrderStatsApi.InviterCommissionDTO::inviterId, Function.identity()))
              : Map.<Long, OrderStatsApi.InviterCommissionDTO>of();
      boolean showPrepay =
          canSeeInviterCommission && scope.shopId() == null && scope.productKeyword() == null;
      var applicants =
          matched.stream()
              .filter(id -> scope.ownerId() == null || scope.ownerId().equals(id))
              .toList();
      var creatorFilter = scope.matchedKolIds();
      if (scope.kolId() != null) {
        creatorFilter =
            creatorFilter == null || creatorFilter.contains(scope.kolId())
                ? List.of(scope.kolId())
                : List.of();
      }
      var paidCommissions =
          canSeeInviterCommission
              ? orders.inviterCommissionExpenses(scoped, period.from(), period.until()).stream()
                  .collect(
                      Collectors.toMap(
                          OrderStatsApi.InviterExpense::inviterId,
                          OrderStatsApi.InviterExpense::amount))
              : Map.<Long, BigDecimal>of();
      var prepayByApplicant =
          showPrepay
              ? prepays.paidByApplicant(applicants, creatorFilter, period.from(), period.until())
              : Map.<Long, BigDecimal>of();
      rows =
          rows.stream()
              .map(
                  row -> {
                    var best = top.get(row.entityId());
                    var creator = best == null ? null : names.get(best.creatorId());
                    var commission = commissions.get(row.entityId());
                    return row.withInviterMetrics(
                        best == null
                            ? null
                            : new BestCreator(
                                best.creatorId(),
                                creator == null ? null : creator.name(),
                                best.netSalesAmount(),
                                creator == null ? null : creator.kolCode()),
                        commission == null ? null : commission.estimated().add(commission.actual()),
                        canSeeInviterCommission && matchedIds.contains(row.entityId())
                            ? paidCommissions.getOrDefault(
                                row.entityId(), BigDecimal.ZERO.setScale(2))
                            : null,
                        showPrepay && matchedIds.contains(row.entityId())
                            ? prepayByApplicant.getOrDefault(
                                row.entityId(), BigDecimal.ZERO.setScale(2))
                            : null);
                  })
              .toList();
      long newInvitations =
          firstInvitations.stream()
              .filter(invitation -> matchedIds.contains(invitation.bdUserId()))
              .filter(
                  invitation ->
                      !invitation.startTime().isBefore(period.from())
                          && invitation.startTime().isBefore(period.until()))
              .count();
      long pending =
          creators.countPendingReview(
              directory.stream()
                  .filter(k -> k.bdUserId() != null && matchedIds.contains(k.bdUserId()))
                  .filter(k -> scope.kolId() == null || scope.kolId().equals(k.id()))
                  .map(KolRefDTO::id)
                  .toList());
      BigDecimal estimated =
          commissions.values().stream()
              .map(OrderStatsApi.InviterCommissionDTO::estimated)
              .reduce(BigDecimal::add)
              .orElse(null);
      BigDecimal actual =
          commissions.values().stream()
              .map(OrderStatsApi.InviterCommissionDTO::actual)
              .reduce(BigDecimal::add)
              .orElse(null);
      inviterCards =
          new InviterCards(
              matched.size(),
              newInvitations,
              pending,
              estimated == null ? null : estimated.add(actual),
              estimated,
              actual);
    }
    return new Data(
        total.meta(),
        new Summary(
            total.summary(),
            selling(rows),
            active,
            invitedCount,
            effectiveCount,
            sellingCreators,
            creatorCards,
            inviterCards,
            null),
        prior == null
            ? null
            : new Summary(total.previous(), selling(previous), null, null, null, null),
        total.change(),
        rows,
        board == Board.CREATOR
            ? creatorUnavailable(commissionVisible)
            : inviterUnavailable(inviterCards, canSeeInviterCommission));
  }

  private static List<UnavailableDTO> inviterUnavailable(InviterCards cards, boolean authorized) {
    var fields = new ArrayList<UnavailableDTO>();
    if (!authorized) {
      fields.add(new UnavailableDTO("prepayExpense", "COMMISSION_FORBIDDEN"));
      fields.add(new UnavailableDTO("totalExpense", "COMMISSION_FORBIDDEN"));
    }
    // Shop/product scope leaves prepayExpense and totalExpense null without an unavailable entry:
    // the dashboard renders dash for plain nulls and "in development" for listed unavailable
    // fields.
    if (!authorized || cards.totalCommission() == null) {
      fields.add(
          new UnavailableDTO(
              "totalEstimatedCommission",
              authorized ? "NO_VERIFIED_COMMISSION" : "COMMISSION_FORBIDDEN"));
    }
    return List.copyOf(fields);
  }

  private CreatorCards creatorCards(
      ScopeDTO scope,
      StatsPeriod period,
      List<KolRefDTO> directory,
      Set<Long> matched,
      boolean commissionVisible,
      boolean income) {
    var shopCreators =
        scope.shopId() == null ? null : new java.util.HashSet<>(orders.paidCreatorIds(scope));
    var eligible =
        directory.stream()
            .filter(k -> matched.contains(k.id()))
            .filter(k -> scope.inviterId() == null || scope.inviterId().equals(k.bdUserId()))
            .filter(
                k ->
                    scope.matchedInviterIds() == null
                        || (k.bdUserId() != null
                            && scope.matchedInviterIds().contains(k.bdUserId())))
            .filter(k -> shopCreators == null || shopCreators.contains(k.id()))
            .toList();
    var now = Instant.now();
    var statusUntil = period.until().isBefore(now) ? period.until() : now;
    var valid =
        period.from().isBefore(statusUntil)
            ? creators.countEnabledDuring(
                scope.tenantId(),
                eligible.stream().map(KolRefDTO::id).toList(),
                period.from(),
                statusUntil)
            : null;
    var commission =
        commissionVisible ? orders.creatorCommission(scope, period.from(), period.until()) : null;
    var cutoff = StatsPeriod.resolve(null, null, true);
    var ids = eligible.stream().map(KolRefDTO::id).toList();
    BigDecimal paid = null;
    BigDecimal prepaid = null;
    if (income && commissionVisible) {
      paid =
          ids.isEmpty()
              ? BigDecimal.ZERO
              : orders.creatorCommissionExpenses(scope, cutoff.from(), cutoff.until()).stream()
                  .map(OrderStatsApi.CreatorCommissionExpense::amount)
                  .reduce(BigDecimal.ZERO, BigDecimal::add);
      if (scope.shopId() == null) {
        prepaid =
            prepays.paidByCreator(ids, cutoff.from(), cutoff.until()).values().stream()
                .reduce(BigDecimal.ZERO, BigDecimal::add);
      }
    }
    return new CreatorCards(
        valid,
        income
            ? firstInvitations(scope).stream()
                .filter(i -> scope.ownerId() == null || scope.ownerId().equals(i.bdUserId()))
                .filter(i -> scope.inviterId() == null || scope.inviterId().equals(i.bdUserId()))
                .filter(
                    i ->
                        scope.matchedInviterIds() == null
                            || scope.matchedInviterIds().contains(i.bdUserId()))
                .filter(i -> shopCreators == null || shopCreators.contains(i.kolId()))
                .count()
            : eligible.stream().filter(k -> k.bdUserId() != null).count(),
        orders.creatorSpuCount(scope, period.from(), period.until()),
        commission == null ? null : commission.total(),
        commission == null || commission.total() == null || commission.clawback() == null
            ? null
            : commission.total().add(commission.clawback()),
        commission == null ? null : commission.clawback(),
        income ? cutoff.endDate() : null,
        paid,
        prepaid,
        paid == null ? null : paid.add(prepaid == null ? BigDecimal.ZERO : prepaid));
  }

  private static List<UnavailableDTO> creatorUnavailable(boolean authorized) {
    var fields = new ArrayList<UnavailableDTO>();
    fields.add(new UnavailableDTO("netCommission", "WEIDIAN_SETTLEMENT_PENDING"));
    if (!authorized) {
      fields.add(new UnavailableDTO("commissionRate", "COMMISSION_FORBIDDEN"));
    }
    if (!authorized) {
      for (String field :
          List.of(
              "estimatedCommission",
              "commissionExpense",
              "cumulativeCommission",
              "withdrawableAmount")) {
        fields.add(new UnavailableDTO(field, "COMMISSION_FORBIDDEN"));
      }
    }
    return List.copyOf(fields);
  }

  private List<KolOwnershipDTO> firstInvitations(ScopeDTO scope) {
    var firstOwner = new HashMap<Long, KolOwnershipDTO>();
    ownership
        .createdBetween(Instant.EPOCH, Instant.now())
        .forEach(
            entry ->
                firstOwner.merge(
                    entry.kolId(), entry, (a, b) -> a.startTime().isAfter(b.startTime()) ? b : a));
    return firstOwner.values().stream()
        .filter(entry -> scope.kolId() == null || scope.kolId().equals(entry.kolId()))
        .filter(
            entry -> scope.matchedKolIds() == null || scope.matchedKolIds().contains(entry.kolId()))
        .filter(entry -> entry.bdUserId() != null)
        .toList();
  }

  private static List<RankFactsDTO> withInactivePeriods(
      List<RankFactsDTO> facts, List<Long> matched) {
    var existing = facts.stream().map(RankFactsDTO::entityId).collect(Collectors.toSet());
    var result = new ArrayList<>(facts);
    matched.stream()
        .filter(id -> !existing.contains(id))
        .forEach(
            id ->
                result.add(
                    new RankFactsDTO(
                        id,
                        0,
                        0,
                        0,
                        0,
                        0,
                        BigDecimal.ZERO,
                        BigDecimal.ZERO,
                        BigDecimal.ZERO,
                        0,
                        null,
                        null,
                        0)));
    return result;
  }

  private static List<Row> peopleRows(
      List<OrderStatsApi.RankFactsDTO> facts,
      Map<Long, Identity> identities,
      List<Long> matched,
      boolean search) {
    var matches = new java.util.HashSet<>(matched);
    return facts.stream()
        .filter(f -> !search || matches.contains(f.entityId()))
        .map(
            f -> {
              var identity = identities.get(f.entityId());
              var metrics =
                  StatsOverviewService.metrics(
                      new TotalsDTO(
                          f.paidOrders(),
                          f.units(),
                          f.sales(),
                          f.cohortRefunds(),
                          f.completedRefunds(),
                          f.refundedOrders(),
                          null));
              return new Row(
                  f.entityId().toString(),
                  identity == null ? null : identity.name(),
                  identity == null ? null : identity.code(),
                  identity == null ? null : identity.related(),
                  identity == null ? null : identity.enabled(),
                  identity == null ? null : identity.social(),
                  f.entityId(),
                  null,
                  null,
                  identity == null ? null : identity.invited(),
                  identity == null ? null : identity.effective(),
                  f.kolCount(),
                  f.spuCount(),
                  f.lastPaidAt(),
                  f.lastRefundedAt(),
                  metrics,
                  null,
                  null,
                  identity == null ? null : identity.primaryPlatform(),
                  f.linkCount(),
                  identity == null ? null : identity.commissionRate(),
                  identity == null ? null : identity.relationStatus());
            })
        .toList();
  }

  private static long sellingProducts(List<Row> rows) {
    return rows.stream()
        .filter(row -> row.sourceItemId() != null && row.metrics().paidOrderCount() > 0)
        .count();
  }

  private static long selling(List<Row> rows) {
    return rows.stream()
        .filter(r -> r.metrics().paidOrderCount() > 0 && !"0".equals(r.id()))
        .count();
  }

  private static boolean matches(Identity person, String keyword) {
    if (keyword == null || keyword.isBlank()) {
      return true;
    }
    String needle = keyword.strip().toLowerCase(Locale.ROOT);
    return Objects.toString(person.name(), "").toLowerCase(Locale.ROOT).contains(needle)
        || Objects.toString(person.code(), "").toLowerCase(Locale.ROOT).contains(needle)
        || (person.social() != null
            && person.social().stream().anyMatch(s -> s.toLowerCase(Locale.ROOT).contains(needle)));
  }

  private static String display(BdUserDTO bd) {
    return bd.nickname() == null || bd.nickname().isBlank() ? bd.username() : bd.nickname();
  }

  static Comparator<Row> comparator(Board board, StatsRanking sorting, String key) {
    boolean valid =
        switch (key) {
          case "refundedOrderCount" -> board == Board.PRODUCT;
          case "invitedCount", "effectiveCount", "totalEstimatedCommission" ->
              board == Board.INVITER;
          case "kolCount" -> board != Board.CREATOR;
          case "spuCount", "linkCount", "commissionRate" -> board == Board.CREATOR;
          case "averageOrderAmount", "amountRefundRate" -> board != Board.PRODUCT;
          case "paidOrderCount",
              "units",
              "salesAmount",
              "cohortRefundAmount",
              "completedRefundAmount",
              NET,
              "periodRefundedOrderRate" ->
              true;
          default -> false;
        };
    if (!valid) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED);
    }
    Comparator<Row> primary =
        switch (key) {
          case "invitedCount" -> sorting.compare(Row::invitedCount);
          case "totalEstimatedCommission" -> sorting.compare(Row::totalEstimatedCommission);
          case "effectiveCount" -> sorting.compare(Row::effectiveCount);
          case "kolCount" -> sorting.compare(Row::kolCount);
          case "spuCount" -> sorting.compare(Row::spuCount);
          case "linkCount" -> sorting.compare(Row::linkCount);
          case "commissionRate" -> sorting.compare(Row::commissionRate);
          case "paidOrderCount" -> sorting.compare(r -> r.metrics().paidOrderCount());
          case "units" -> sorting.compare(r -> r.metrics().units());
          case "refundedOrderCount" -> sorting.compare(r -> r.metrics().refundedOrderCount());
          case "salesAmount" -> sorting.compare(r -> r.metrics().salesAmount());
          case "cohortRefundAmount" -> sorting.compare(r -> r.metrics().cohortRefundAmount());
          case "completedRefundAmount" -> sorting.compare(r -> r.metrics().completedRefundAmount());
          case "averageOrderAmount" -> sorting.compare(r -> r.metrics().averageOrderAmount());
          case "amountRefundRate" -> sorting.compare(r -> r.metrics().amountRefundRate());
          case "periodRefundedOrderRate" ->
              sorting.compare(r -> r.metrics().periodRefundedOrderRate());
          default -> sorting.compare(r -> r.metrics().netSalesAmount());
        };
    return primary
        .thenComparing(
            "completedRefundAmount".equals(key) ? Row::lastRefundedAt : Row::lastPaidAt,
            Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(Row::id);
  }

  private record Identity(
      String name,
      String code,
      String related,
      boolean enabled,
      List<String> social,
      Long invited,
      Long effective,
      String primaryPlatform,
      BigDecimal commissionRate,
      String relationStatus) {}

  private record Data(
      MetaDTO meta,
      Summary summary,
      Summary previous,
      ChangesDTO change,
      List<Row> rows,
      List<UnavailableDTO> unavailable) {}

  public record Summary(
      MetricsDTO metrics,
      long sellingCount,
      Long activeCount,
      Long invitedCount,
      Long effectiveCount,
      Long sellingCreatorCount,
      CreatorCards creatorCards,
      InviterCards inviterCards,
      Long totalSpuCount) {
    public Summary(
        MetricsDTO metrics,
        long sellingCount,
        Long activeCount,
        Long invitedCount,
        Long effectiveCount,
        Long sellingCreatorCount) {
      this(
          metrics,
          sellingCount,
          activeCount,
          invitedCount,
          effectiveCount,
          sellingCreatorCount,
          null,
          null,
          null);
    }
  }

  public record InviterCards(
      long inviterCount,
      long newInvitations,
      long pendingCreators,
      BigDecimal totalCommission,
      BigDecimal estimatedCommission,
      BigDecimal actualCommission) {}

  public record BestCreator(Long id, String name, BigDecimal netSalesAmount, String code) {}

  public record CreatorCards(
      Long periodEffectiveCount,
      long relationshipCount,
      long spuCount,
      BigDecimal totalCommission,
      BigDecimal commissionBeforeClawback,
      BigDecimal commissionClawback,
      LocalDate expenseThrough,
      BigDecimal paidCommission,
      BigDecimal paidPrepay,
      BigDecimal cumulativeExpense) {}

  public record CreatorMoney(
      BigDecimal estimatedCommission,
      BigDecimal commissionExpense,
      BigDecimal cumulativeCommission,
      BigDecimal paidPrepay,
      BigDecimal withdrawableAmount) {}

  public record Row(
      String id,
      String name,
      String code,
      String related,
      Boolean enabled,
      List<String> social,
      Long entityId,
      Long shopId,
      Integer rank,
      Long invitedCount,
      Long effectiveCount,
      Long kolCount,
      Long spuCount,
      Instant lastPaidAt,
      Instant lastRefundedAt,
      MetricsDTO metrics,
      String imageUrl,
      String sourceItemId,
      String primaryPlatform,
      Long linkCount,
      BigDecimal commissionRate,
      String relationStatus,
      BestCreator bestCreator,
      BigDecimal totalEstimatedCommission,
      BigDecimal prepayExpense,
      BigDecimal totalExpense,
      Long onSaleShopCount,
      Long linkedCreatorCount,
      CreatorMoney creatorMoney) {
    public Row(
        String id,
        String name,
        String code,
        String related,
        Boolean enabled,
        List<String> social,
        Long entityId,
        Long shopId,
        Integer rank,
        Long invitedCount,
        Long effectiveCount,
        Long kolCount,
        Long spuCount,
        Instant lastPaidAt,
        Instant lastRefundedAt,
        MetricsDTO metrics,
        String imageUrl,
        String sourceItemId,
        String primaryPlatform,
        Long linkCount,
        BigDecimal commissionRate,
        String relationStatus) {
      this(
          id,
          name,
          code,
          related,
          enabled,
          social,
          entityId,
          shopId,
          rank,
          invitedCount,
          effectiveCount,
          kolCount,
          spuCount,
          lastPaidAt,
          lastRefundedAt,
          metrics,
          imageUrl,
          sourceItemId,
          primaryPlatform,
          linkCount,
          commissionRate,
          relationStatus,
          null,
          null,
          null,
          null,
          null,
          null,
          null);
    }

    Row withCreatorMoney(CreatorMoney money) {
      return new Row(
          id,
          name,
          code,
          related,
          enabled,
          social,
          entityId,
          shopId,
          rank,
          invitedCount,
          effectiveCount,
          kolCount,
          spuCount,
          lastPaidAt,
          lastRefundedAt,
          metrics,
          imageUrl,
          sourceItemId,
          primaryPlatform,
          linkCount,
          commissionRate,
          relationStatus,
          bestCreator,
          totalEstimatedCommission,
          prepayExpense,
          totalExpense,
          onSaleShopCount,
          linkedCreatorCount,
          money);
    }

    Row withInviterMetrics(
        BestCreator best, BigDecimal commission, BigDecimal paid, BigDecimal prepay) {
      return new Row(
          id,
          name,
          code,
          related,
          enabled,
          social,
          entityId,
          shopId,
          rank,
          invitedCount,
          effectiveCount,
          kolCount,
          spuCount,
          lastPaidAt,
          lastRefundedAt,
          metrics,
          imageUrl,
          sourceItemId,
          primaryPlatform,
          linkCount,
          commissionRate,
          relationStatus,
          best,
          commission,
          prepay,
          // totalExpense is paid commission plus applicant prepayments by payment date; when prepay
          // cannot be attributed (shop/product filter) report null rather than commission-only.
          paid == null || prepay == null ? null : paid.add(prepay),
          onSaleShopCount,
          linkedCreatorCount,
          creatorMoney);
    }

    Row withProductCounts(Integer nextRank, RankingInventory counts) {
      return new Row(
          id,
          name,
          code,
          related,
          enabled,
          social,
          entityId,
          shopId,
          nextRank,
          invitedCount,
          effectiveCount,
          kolCount,
          spuCount,
          lastPaidAt,
          lastRefundedAt,
          metrics,
          imageUrl,
          sourceItemId,
          primaryPlatform,
          linkCount,
          commissionRate,
          relationStatus,
          null,
          null,
          null,
          null,
          counts == null ? null : counts.onSaleShopCount(),
          counts == null ? null : counts.linkedCreatorCount(),
          creatorMoney);
    }
  }

  public record Result(
      MetaDTO meta,
      Summary summary,
      Summary previous,
      ChangesDTO change,
      PageResult<Row> ranking,
      List<UnavailableDTO> unavailable,
      String sortBy,
      String sortDirection,
      String keyword) {}

  public record Option(Long id, String name, String code) {}

  public record Options(List<Option> shops, List<Option> creators, List<Option> inviters) {}
}
