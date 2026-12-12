package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.kol.api.KolApi;
import com.tcrm.admin.kol.api.KolRateDTO;
import com.tcrm.admin.kol.api.KolRefDTO;
import com.tcrm.admin.product.api.KolItemSalesQuery;
import com.tcrm.admin.product.api.KolItemSalesTotal;
import com.tcrm.admin.product.api.KolItemVisitQuery;
import com.tcrm.admin.product.api.KolItemVisitTotal;
import com.tcrm.admin.product.mapper.KolCleanupItemMapper;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskItemMapper;
import com.tcrm.admin.product.mapper.ShopMapper;
import com.tcrm.admin.product.model.KolCleanupLatestRow;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSyncItemLatest;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.security.api.AccountDTO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.PageResult;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Creator-item page (task 39). OWN-scope staff see mappings of their assigned KOLs. An empty filter
 * lists the company. Sales are loaded once for the current page. Visits are loaded only for the
 * detail.
 */
@Service
public class KolItemService {
  private final KolItemMapper items;
  private final ProductMapper products;
  private final ShopMapper shops;
  private final ProductSyncTaskItemMapper syncItems;
  private final KolCleanupItemMapper cleanups;
  private final KolApi kols;
  private final KolItemSalesQuery sales;
  private final KolItemVisitQuery visits;
  private final CurrentUserContext current;

  public KolItemService(
      KolItemMapper items,
      ProductMapper products,
      ShopMapper shops,
      ProductSyncTaskItemMapper syncItems,
      KolCleanupItemMapper cleanups,
      KolApi kols,
      KolItemSalesQuery sales,
      KolItemVisitQuery visits,
      CurrentUserContext current) {
    this.items = items;
    this.products = products;
    this.shops = shops;
    this.syncItems = syncItems;
    this.cleanups = cleanups;
    this.kols = kols;
    this.sales = sales;
    this.visits = visits;
    this.current = current;
  }

  public PageResult<KolItemView> page(KolItemFilterDTO filter) {
    AccountDTO user = current.user();
    List<Long> kolIds = visibleKolIds(user, filter.kolKeyword());
    if (kolIds != null && kolIds.isEmpty()) {
      return new PageResult<>(List.of(), 0, filter.page(), filter.size());
    }
    String linkCode = filter.linkCode() == null ? null : filter.linkCode().toUpperCase(Locale.ROOT);
    Instant now = Instant.now();
    var query =
        new LambdaQueryWrapper<KolItemDO>()
            .eq(linkCode != null, KolItemDO::getLinkCode, linkCode)
            .in(kolIds != null, KolItemDO::getKolId, kolIds == null ? List.of() : kolIds)
            .eq(filter.shopId() != null, KolItemDO::getShopId, filter.shopId())
            .eq(filter.sourceProductId() != null, KolItemDO::getProductId, filter.sourceProductId())
            .eq(filter.targetItemId() != null, KolItemDO::getWeidianItemId, filter.targetItemId());
    String source =
        "SELECT 1 FROM crm_product p WHERE p.id = crm_kol_item.product_id"
            + " AND p.tenant_id = crm_kol_item.tenant_id AND NOT p.is_deleted";
    if (filter.sourceItemId() != null) {
      query.exists(source + " AND p.weidian_item_id = {0}", filter.sourceItemId());
    }
    if (filter.productKeyword() != null) {
      query.and(
          names ->
              names
                  .apply(
                      "strpos(lower(crm_kol_item.item_name), lower({0})) > 0",
                      filter.productKeyword())
                  .or()
                  .exists(
                      source + " AND strpos(lower(p.name), lower({0})) > 0",
                      filter.productKeyword()));
    }
    applyStatus(query, filter.status(), now);
    query.orderByDesc(KolItemDO::getCreateTime).orderByDesc(KolItemDO::getId);
    var result = items.selectPage(new Page<>(filter.page(), filter.size()), query);
    List<KolItemDO> rows = result.getRecords();
    if (rows.isEmpty()) {
      return new PageResult<>(List.of(), result.getTotal(), filter.page(), filter.size());
    }
    Context ctx = load(rows, false, filter.sourceItemId() != null);
    return new PageResult<>(
        rows.stream().map(row -> toView(row, ctx, now)).toList(),
        result.getTotal(),
        filter.page(),
        filter.size());
  }

  /**
   * Same rule as {@link KolItemStatus#mapping}. The null {@code valid_from} branch cannot occur in
   * the table.
   */
  private static void applyStatus(LambdaQueryWrapper<KolItemDO> query, String status, Instant now) {
    if (KolItemStatus.ENABLED.equals(status)) {
      query.and(
          group ->
              group
                  .isNotNull(KolItemDO::getValidFrom)
                  .le(KolItemDO::getValidFrom, now)
                  .and(
                      open ->
                          open.isNull(KolItemDO::getValidTo).or().gt(KolItemDO::getValidTo, now)));
      return;
    }
    if (KolItemStatus.DISABLED.equals(status)) {
      query.and(
          group ->
              group
                  .isNull(KolItemDO::getValidFrom)
                  .or()
                  .gt(KolItemDO::getValidFrom, now)
                  .or(
                      closed ->
                          closed.isNotNull(KolItemDO::getValidTo).le(KolItemDO::getValidTo, now)));
    }
  }

  public KolItemDetail detail(long id) {
    AccountDTO user = current.user();
    KolItemDO row = items.selectById(id);
    if (row == null) {
      throw new BusinessException(ErrorCode.COMMON_NOT_FOUND);
    }
    if (!visible(user, row.getKolId())) {
      throw new BusinessException(ErrorCode.AUTH_FORBIDDEN);
    }
    Instant now = Instant.now();
    Context ctx = load(List.of(row), true, false);
    KolItemView view = toView(row, ctx, now);
    KolItemSalesTotal sale = ctx.sales().get(row.getId());
    KolCleanupLatestRow cleanup = ctx.cleanups().get(row.getId());
    return new KolItemDetail(
        view,
        WeidianItemUrls.of(view.sourceItemId()),
        ctx.visits().getOrDefault(row.getId(), 0L),
        view.payAmount(),
        KolItemStatus.money(sale == null ? null : sale.refundAmount()),
        cleanup == null ? null : cleanup.getCleanupTime(),
        cleanup == null ? null : cleanup.getReason(),
        cleanup == null ? null : cleanup.getFailReason());
  }

  /**
   * Null means no KOL restriction. An empty list means the page is empty and must not be queried.
   */
  private List<Long> visibleKolIds(AccountDTO user, String keyword) {
    List<Long> scoped = null;
    if (user.ownScope()) {
      scoped = kols.listByBdUserId(user.id()).stream().map(KolRefDTO::id).toList();
      if (scoped.isEmpty()) {
        return List.of();
      }
    }
    if (keyword == null) {
      return scoped;
    }
    List<Long> matched = kols.findIdsByKeyword(keyword);
    if (matched.isEmpty()) {
      return List.of();
    }
    if (scoped == null) {
      return matched;
    }
    Set<Long> allow = new HashSet<>(scoped);
    return matched.stream().filter(allow::contains).toList();
  }

  private boolean visible(AccountDTO user, Long kolId) {
    if (!user.ownScope()) {
      return true;
    }
    return kols.listByBdUserId(user.id()).stream().anyMatch(kol -> kol.id().equals(kolId));
  }

  private Context load(List<KolItemDO> rows, boolean withVisits, boolean withSync) {
    List<Long> ids = rows.stream().map(KolItemDO::getId).toList();
    Map<Long, KolItemSalesTotal> saleMap = new HashMap<>();
    for (KolItemSalesTotal row : sales.sumByKolItemIds(ids)) {
      saleMap.put(row.kolItemId(), row);
    }
    Map<Long, Long> visitMap = new HashMap<>();
    if (withVisits) {
      for (KolItemVisitTotal row : visits.countByKolItemIds(ids)) {
        visitMap.put(row.kolItemId(), row.visitCount());
      }
    }
    Map<Long, KolCleanupLatestRow> cleanupMap = new HashMap<>();
    for (KolCleanupLatestRow row : cleanups.listByKolItemIds(ids)) {
      cleanupMap.putIfAbsent(row.getKolItemId(), row);
    }
    // A copy's latest sync result is loaded only when the list is filtered by source item
    // (design §6.2); the unfiltered creator-item page does not need it.
    Map<Long, ProductSyncItemLatest> syncMap = new HashMap<>();
    if (withSync) {
      for (ProductSyncItemLatest row : syncItems.latestByKolItemIds(ids)) {
        syncMap.putIfAbsent(row.getKolItemId(), row);
      }
    }
    return new Context(
        kolMap(rows),
        productMap(rows),
        shopMap(rows),
        rateMap(rows),
        saleMap,
        visitMap,
        cleanupMap,
        syncMap);
  }

  private Map<Long, KolRefDTO> kolMap(List<KolItemDO> rows) {
    Set<Long> wanted = new HashSet<>();
    rows.stream().map(KolItemDO::getKolId).filter(Objects::nonNull).forEach(wanted::add);
    Map<Long, KolRefDTO> map = new HashMap<>();
    for (KolRefDTO kol : kols.listByIds(wanted)) {
      map.put(kol.id(), kol);
    }
    return map;
  }

  private Map<Long, ProductDO> productMap(List<KolItemDO> rows) {
    Set<Long> wanted = new HashSet<>();
    rows.stream().map(KolItemDO::getProductId).filter(Objects::nonNull).forEach(wanted::add);
    Map<Long, ProductDO> map = new HashMap<>();
    if (wanted.isEmpty()) {
      return map;
    }
    for (ProductDO product :
        products.selectList(new LambdaQueryWrapper<ProductDO>().in(ProductDO::getId, wanted))) {
      map.put(product.getId(), product);
    }
    return map;
  }

  private Map<Long, ShopDO> shopMap(List<KolItemDO> rows) {
    Set<Long> wanted = new HashSet<>();
    rows.stream().map(KolItemDO::getShopId).filter(Objects::nonNull).forEach(wanted::add);
    Map<Long, ShopDO> map = new HashMap<>();
    if (wanted.isEmpty()) {
      return map;
    }
    for (ShopDO shop :
        shops.selectList(new LambdaQueryWrapper<ShopDO>().in(ShopDO::getId, wanted))) {
      map.put(shop.getId(), shop);
    }
    return map;
  }

  private Map<Long, String> rateMap(List<KolItemDO> rows) {
    Set<Long> wanted = new HashSet<>();
    rows.stream().map(KolItemDO::getKolId).filter(Objects::nonNull).forEach(wanted::add);
    Map<Long, String> map = new HashMap<>();
    for (KolRateDTO rate : kols.listRatesByIds(wanted)) {
      map.put(rate.kolId(), rate.rateText());
    }
    return map;
  }

  private static KolItemView toView(KolItemDO row, Context ctx, Instant now) {
    KolRefDTO kol = ctx.kols().get(row.getKolId());
    ProductDO product = ctx.products().get(row.getProductId());
    ShopDO shop = ctx.shops().get(row.getShopId());
    KolItemSalesTotal sale = ctx.sales().get(row.getId());
    KolCleanupLatestRow cleanup = ctx.cleanups().get(row.getId());
    ProductSyncItemLatest sync = ctx.syncItems().get(row.getId());
    String sourceItemId = product == null ? null : product.getWeidianItemId();
    String image = product == null ? null : blankToNull(product.getImageUrl());
    String name =
        product != null && !blank(product.getName()) ? product.getName() : row.getItemName();
    return new KolItemView(
        row.getId(),
        row.getLinkCode(),
        name,
        image,
        row.getKolId(),
        kol == null ? null : kol.kolCode(),
        kol == null ? null : kol.name(),
        row.getShopId(),
        shop == null ? null : shop.getShopName(),
        shop == null ? null : shop.getShopCode(),
        KolItemStatus.CHANNEL,
        row.getWeidianItemId(),
        WeidianItemUrls.of(row.getWeidianItemId()),
        sourceItemId,
        product == null ? null : KolItemStatus.CHANNEL,
        ctx.rates().get(row.getKolId()),
        sale == null ? 0L : sale.salesQuantity(),
        KolItemStatus.money(sale == null ? null : sale.payAmount()),
        KolItemStatus.mapping(now, row.getValidFrom(), row.getValidTo()),
        KolItemStatus.cleanup(cleanup == null ? null : cleanup.getStatus()),
        row.getCreateTime(),
        sync == null ? null : sync.getStatus(),
        sync == null ? null : sync.getFinishedAt(),
        sync == null ? null : sync.getErrorMessage());
  }

  private static String blankToNull(String value) {
    return blank(value) ? null : value;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  private record Context(
      Map<Long, KolRefDTO> kols,
      Map<Long, ProductDO> products,
      Map<Long, ShopDO> shops,
      Map<Long, String> rates,
      Map<Long, KolItemSalesTotal> sales,
      Map<Long, Long> visits,
      Map<Long, KolCleanupLatestRow> cleanups,
      Map<Long, ProductSyncItemLatest> syncItems) {}
}
