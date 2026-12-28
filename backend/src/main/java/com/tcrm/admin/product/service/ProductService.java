package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.product.api.ProductInventoryApi;
import com.tcrm.admin.product.api.ProductStatusChangedEvent;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSkuMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.mapper.ShopMapper;
import com.tcrm.admin.product.model.ProductChildRow;
import com.tcrm.admin.product.model.ProductCopyTotal;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSkuDO;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.PageResult;
import com.tcrm.admin.shared.TransactionalEvents;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Original product management (task 05 §4.2, §4.4). Who may read or write is declared on the
 * controller with permission codes.
 */
@Service
public class ProductService {
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

  /** Interface value of a product without a sync state row (ADR-041 §3). */
  public static final String NOT_TRACKED = "NOT_TRACKED";

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final TypeReference<List<String>> IMAGES = new TypeReference<>() {};
  private static final TypeReference<List<ProductSkuDTO.AttrValue>> ATTR_VALUES =
      new TypeReference<>() {};

  private final ProductMapper products;
  private final ShopMapper shops;
  private final KolItemMapper kolItems;
  private final ProductSkuMapper skus;
  private final ProductSyncStateMapper syncStates;
  private final ProductCodeGenerator codes;
  private final CurrentUserContext current;
  private final ApplicationEventPublisher events;
  private final ProductInventoryApi inventory;

  public ProductService(
      ProductMapper products,
      ShopMapper shops,
      KolItemMapper kolItems,
      ProductSkuMapper skus,
      ProductSyncStateMapper syncStates,
      ProductCodeGenerator codes,
      CurrentUserContext current,
      ApplicationEventPublisher events,
      ProductInventoryApi inventory) {
    this.products = products;
    this.shops = shops;
    this.kolItems = kolItems;
    this.skus = skus;
    this.syncStates = syncStates;
    this.codes = codes;
    this.current = current;
    this.events = events;
    this.inventory = inventory;
  }

  public Map<Long, Instant> adjustmentTimes(List<ProductDTO> page) {
    if (page.isEmpty()) {
      return Map.of();
    }
    return products.adjustments(page.stream().map(ProductDTO::id).toList()).stream()
        .collect(
            Collectors.toMap(
                ProductMapper.Adjustment::productId, ProductMapper.Adjustment::adjustedAt));
  }

  public PageResult<ProductDTO> page(ProductFilterDTO filter) {
    String keyword = filter.keyword() == null ? "" : filter.keyword().strip();
    String pattern = keyword.isEmpty() ? null : "%" + ProductRules.escapeLike(keyword) + "%";
    String category =
        filter.category() == null || filter.category().isBlank() ? null : filter.category().strip();
    String name = ProductRules.blankToNull(filter.name());
    String itemId = ProductRules.blankToNull(filter.itemId());
    Long ownerId = current.user().ownScope() ? current.id() : null;
    String adjustedOrder =
        filter.adjustedOrder() == null || filter.adjustedOrder().isBlank()
            ? null
            : filter.adjustedOrder();
    var query =
        new LambdaQueryWrapper<ProductDO>()
            .apply(
                !keyword.isEmpty(),
                "(product_code ILIKE {0} OR name ILIKE {1} OR weidian_item_id ILIKE {2})",
                pattern,
                pattern,
                pattern)
            .eq(filter.shopId() != null, ProductDO::getShopId, filter.shopId())
            .eq(filter.status() != null, ProductDO::getStatus, filter.status())
            .eq(category != null, ProductDO::getCategory, category)
            .apply(
                name != null,
                "name ILIKE {0}",
                name == null ? null : "%" + ProductRules.escapeLike(name) + "%")
            .eq(itemId != null, ProductDO::getWeidianItemId, itemId)
            .ge(
                filter.createdFrom() != null,
                ProductDO::getCreateTime,
                startOfDay(filter.createdFrom()))
            .lt(
                filter.createdTo() != null,
                ProductDO::getCreateTime,
                filter.createdTo() == null ? null : startOfDay(filter.createdTo().plusDays(1)))
            .ge(filter.minPrice() != null, ProductDO::getPrice, filter.minPrice())
            .le(filter.maxPrice() != null, ProductDO::getPrice, filter.maxPrice())
            .orderByDesc(adjustedOrder == null, ProductDO::getCreateTime, ProductDO::getId);
    if (adjustedOrder != null) {
      query.last(
          "ORDER BY (SELECT MAX(l.update_time) FROM crm_product_update_log l "
              + "WHERE l.product_id = crm_product.id AND l.tenant_id = crm_product.tenant_id) "
              + ("asc".equals(adjustedOrder) ? "ASC" : "DESC")
              + " NULLS LAST, id DESC");
    }
    if (filter.minSales() != null || filter.maxSales() != null) {
      String sales =
          "COALESCE((SELECT SUM(oi.quantity) "
              + ProductMapper.PAID_SALES_FROM
              + " AND COALESCE(mapped.product_id, oi.product_id) = crm_product.id AND oi.tenant_id = crm_product.tenant_id"
              + (ownerId == null ? "" : " AND o.bd_user_id = {2}")
              + "), 0) BETWEEN {0} AND {1}";
      long from = filter.minSales() == null ? 0 : filter.minSales();
      long to = filter.maxSales() == null ? Long.MAX_VALUE : filter.maxSales();
      if (ownerId == null) {
        query.apply(sales, from, to);
      } else {
        query.apply(sales, from, to, ownerId);
      }
    }
    query.apply(
        filter.syncStatus() != null,
        "COALESCE((SELECT s.sync_status FROM crm_product_sync_state s WHERE s.product_id = crm_product.id AND s.tenant_id = crm_product.tenant_id), 'NOT_TRACKED') = {0}",
        filter.syncStatus());
    query.apply(ProductMapper.MANAGED);
    var result = products.selectPage(new Page<>(filter.page(), filter.size()), query);
    Map<Long, ShopDO> shopMap = shopMap(result.getRecords().stream().map(ProductDO::getShopId));
    var ids = result.getRecords().stream().map(ProductDO::getId).toList();
    Map<Long, Long> sales =
        ids.isEmpty()
            ? Map.of()
            : products.paidSales(ids, ownerId).stream()
                .collect(
                    Collectors.toMap(
                        ProductMapper.ProductSales::productId,
                        ProductMapper.ProductSales::quantity));
    Map<Long, ProductSkuMapper.Summary> summaries =
        ids.isEmpty()
            ? Map.of()
            : skus.summarize(ids).stream()
                .collect(Collectors.toMap(ProductSkuMapper.Summary::productId, row -> row));
    var states = stateMap(ids);
    var totals = copyTotals(ids);
    return new PageResult<>(
        result.getRecords().stream()
            .map(
                p ->
                    toDto(
                        p,
                        shopMap,
                        states.get(p.getId()),
                        totals.getOrDefault(p.getId(), 0),
                        List.of(),
                        sales.getOrDefault(p.getId(), 0L),
                        summaries.get(p.getId())))
            .toList(),
        result.getTotal(),
        filter.page(),
        filter.size());
  }

  private static Instant startOfDay(LocalDate date) {
    return date == null ? null : date.atStartOfDay(BUSINESS_ZONE).toInstant();
  }

  public record PendingMother(String shopId, String itemId) {}

  public List<PendingMother> pendingMothers() {
    return products.pendingMothers().stream()
        .map(p -> new PendingMother(p.getShopId().toString(), p.getWeidianItemId()))
        .toList();
  }

  /** Freeze the tenant's target list before a manual refresh, independent of UI filters. */
  public List<Long> refreshTargets() {
    return products
        .selectList(
            new LambdaQueryWrapper<ProductDO>()
                .apply(ProductMapper.MANAGED)
                .select(ProductDO::getId)
                .orderByAsc(ProductDO::getId))
        .stream()
        .map(ProductDO::getId)
        .toList();
  }

  public Map<Long, Integer> childCounts(List<ProductDTO> rows) {
    if (rows.isEmpty()) {
      return Map.of();
    }
    List<Long> ids = rows.stream().map(ProductDTO::id).toList();
    Map<Long, Integer> counts = new HashMap<>();
    for (ProductCopyTotal row :
        kolItems.childCounts(ids, products.registryEnabled(), childOwner())) {
      counts.put(row.getProductId(), row.getTotal());
    }
    return counts;
  }

  public List<ProductChildRow> children(Long id) {
    require(id);
    return kolItems.children(id, products.registryEnabled(), childOwner());
  }

  private Long childOwner() {
    return current.user().ownScope() ? current.id() : null;
  }

  public ProductDTO get(Long id) {
    ProductDO product = require(id);
    return toDto(
        product,
        shopMap(Stream.of(product.getShopId())),
        syncState(id),
        kolItems.countCurrentByProduct(id),
        skus(id),
        null,
        null);
  }

  public ProductInventoryApi.Inventory inventory(Long id) {
    ProductDO product = require(id);
    return inventory.read(product.getShopId(), product.getWeidianItemId());
  }

  public java.util.List<ProductInventoryApi.DetailBlock> detailBlocks(Long id) {
    require(id);
    ProductSyncStateDO state = syncState(id);
    var blocks = ProductSyncSnapshots.detail(state == null ? null : state.getDetailSnapshot());
    if (blocks == null) {
      return List.of();
    }
    return blocks.stream()
        .filter(
            block ->
                Integer.valueOf(1).equals(block.type()) || Integer.valueOf(2).equals(block.type()))
        .map(
            block ->
                Integer.valueOf(2).equals(block.type())
                    ? new ProductInventoryApi.DetailBlock(null, block.url())
                    : new ProductInventoryApi.DetailBlock(block.text(), null))
        .toList();
  }

  @Transactional(rollbackFor = Exception.class)
  public void deleteFromWeidian(ProductDO product) {
    products.lockShopItem(
        ProductRules.shopItemLockKey(product.getShopId(), product.getWeidianItemId()));
    int updated =
        products.update(
            null,
            new LambdaUpdateWrapper<ProductDO>()
                .eq(ProductDO::getId, product.getId())
                .set(ProductDO::getStatus, 0)
                .set(ProductDO::getDeleted, true)
                .set(ProductDO::getUpdateBy, null)
                .set(ProductDO::getUpdateTime, Instant.now()));
    if (updated == 1) {
      TransactionalEvents.publish(events, new ProductStatusChangedEvent(product.getId()));
    }
  }

  /**
   * Updates editable product fields only (name, category, image, price, rate). Uses a column
   * whitelist so concurrent status changes cannot be overwritten.
   */
  public void update(Long id, EditProductCommand c) {
    require(id);
    Instant now = Instant.now();
    products.update(
        null,
        new LambdaUpdateWrapper<ProductDO>()
            .eq(ProductDO::getId, id)
            .set(ProductDO::getName, c.name().strip())
            .set(ProductDO::getCategory, ProductRules.blankToNull(c.category()))
            .set(ProductDO::getImageUrl, ProductRules.blankToNull(c.imageUrl()))
            .set(ProductDO::getPrice, c.price())
            .set(ProductDO::getRate, c.rate())
            .set(ProductDO::getUpdateBy, current.id())
            .set(ProductDO::getUpdateTime, now));
  }

  /** Updates CRM title and main image without rewriting other catalogue fields. */
  public void updatePresentation(Long id, String name, String imageUrl) {
    updatePresentation(id, name, imageUrl, true);
  }

  public void updateTitle(Long id, String name) {
    updatePresentation(id, name, null, false);
  }

  private void updatePresentation(Long id, String name, String imageUrl, boolean includeImage) {
    int updated =
        products.update(
            null,
            new LambdaUpdateWrapper<ProductDO>()
                .eq(ProductDO::getId, id)
                .set(ProductDO::getName, name.strip())
                .set(includeImage, ProductDO::getImageUrl, ProductRules.blankToNull(imageUrl))
                .set(ProductDO::getUpdateBy, current.id())
                .set(ProductDO::getUpdateTime, Instant.now()));
    if (updated == 0) {
      throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
    }
  }

  ProductDO require(Long id) {
    ProductDO product = products.selectById(id);
    if (product == null || products.outsideRegistry(product.getId())) {
      throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
    }
    return product;
  }

  /** Used by import: reject when (shop, weidian item) is already an exclusive item. */
  boolean isExclusiveItem(Long shopId, String weidianItemId) {
    return kolItems.existsCurrentShopItem(shopId, weidianItemId);
  }

  ProductCodeGenerator codes() {
    return codes;
  }

  ProductMapper products() {
    return products;
  }

  private ProductSyncStateDO syncState(Long productId) {
    return syncStates.selectOne(
        new LambdaQueryWrapper<ProductSyncStateDO>()
            .eq(ProductSyncStateDO::getProductId, productId));
  }

  private Map<Long, ProductSyncStateDO> stateMap(List<Long> productIds) {
    Map<Long, ProductSyncStateDO> map = new HashMap<>();
    if (productIds.isEmpty()) {
      return map;
    }
    for (ProductSyncStateDO state :
        syncStates.selectList(
            new LambdaQueryWrapper<ProductSyncStateDO>()
                .in(ProductSyncStateDO::getProductId, productIds))) {
      map.put(state.getProductId(), state);
    }
    return map;
  }

  /** Valid copy counts of the page in one grouped query (ADR-041 §2). */
  private Map<Long, Integer> copyTotals(List<Long> productIds) {
    Map<Long, Integer> map = new HashMap<>();
    if (productIds.isEmpty()) {
      return map;
    }
    for (ProductCopyTotal row : kolItems.countCurrentByProductIds(productIds)) {
      map.put(row.getProductId(), row.getTotal());
    }
    return map;
  }

  private List<ProductSkuDTO> skus(Long productId) {
    return skus
        .selectList(
            new LambdaQueryWrapper<ProductSkuDO>()
                .eq(ProductSkuDO::getProductId, productId)
                .orderByAsc(ProductSkuDO::getSort, ProductSkuDO::getId))
        .stream()
        .map(ProductService::toSkuDto)
        .toList();
  }

  private static ProductSkuDTO toSkuDto(ProductSkuDO sku) {
    return new ProductSkuDTO(
        sku.getId(),
        sku.getAttrValues() == null || sku.getAttrValues().isBlank()
            ? List.of()
            : JSON.readValue(sku.getAttrValues(), ATTR_VALUES),
        ProductRules.priceText(sku.getPrice()),
        sku.getStock(),
        sku.getImageUrl(),
        sku.getMerchantCode());
  }

  /**
   * Image list of the response. An empty stored array means the list was never refreshed from
   * Weidian, so {@code image_url} is authoritative and returned as the only element (design §5.2).
   */
  private static List<String> images(ProductDO product) {
    List<String> stored =
        product.getImages() == null || product.getImages().isBlank()
            ? List.of()
            : JSON.readValue(product.getImages(), IMAGES);
    if (!stored.isEmpty() || product.getImageUrl() == null) {
      return stored;
    }
    return List.of(product.getImageUrl());
  }

  private Map<Long, ShopDO> shopMap(Stream<Long> ids) {
    Set<Long> wanted = new HashSet<>();
    ids.filter(Objects::nonNull).forEach(wanted::add);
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

  private static ProductDTO toDto(
      ProductDO p,
      Map<Long, ShopDO> shops,
      ProductSyncStateDO state,
      int copyTotal,
      List<ProductSkuDTO> skus,
      Long salesQuantity,
      ProductSkuMapper.Summary summary) {
    ShopDO shop = shops.get(p.getShopId());
    String snapshot = state == null ? null : state.getRemoteSnapshot();
    boolean incomplete = ProductSyncSnapshots.incompleteModels(snapshot);
    int count = summary == null ? skus.size() : summary.modelCount();
    Long stock =
        summary == null
            ? (p.getStock() == null ? null : p.getStock().longValue())
            : summary.totalStock();
    if (incomplete) {
      var read = ProductSyncSnapshots.incompleteSummary(snapshot);
      if (read.count() > 0) {
        count = read.count();
      }
      stock = read.stock();
    }
    BigDecimal minPrice = summary == null ? null : summary.minPrice();
    BigDecimal maxPrice = summary == null ? null : summary.maxPrice();
    return new ProductDTO(
        p.getId(),
        p.getProductCode(),
        p.getShopId(),
        shop == null ? null : shop.getShopName(),
        shop == null ? null : shop.getWeidianShopId(),
        p.getWeidianItemId(),
        p.getName(),
        p.getCategory(),
        p.getImageUrl(),
        images(p),
        p.getPrice(),
        p.getPriceCurrency(),
        p.getRate(),
        p.getStatus(),
        p.getStock(),
        state == null ? null : state.getRevision(),
        snapshot != null && !incomplete,
        state == null ? NOT_TRACKED : state.getSyncStatus(),
        copyTotal,
        state == null ? 0 : state.getCopyFailed(),
        state == null ? null : state.getLastTaskId(),
        state == null ? null : state.getLastSyncedAt(),
        state == null ? null : state.getLastError(),
        skus,
        p.getCreateTime(),
        p.getUpdateTime(),
        salesQuantity,
        count,
        stock,
        minPrice,
        maxPrice);
  }

  /** Lookup by code (case-insensitive input, stored upper case). */
  public ProductDO findByCode(String code) {
    if (code == null || code.isBlank()) {
      return null;
    }
    return products.selectOne(
        new LambdaQueryWrapper<ProductDO>()
            .eq(ProductDO::getProductCode, code.strip().toUpperCase(Locale.ROOT))
            .last("LIMIT 1"));
  }
}
