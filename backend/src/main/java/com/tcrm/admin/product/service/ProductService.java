package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.product.api.ProductStatusChangedEvent;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSkuMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.mapper.ShopMapper;
import com.tcrm.admin.product.model.JsonbStringTypeHandler;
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
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

  public ProductService(
      ProductMapper products,
      ShopMapper shops,
      KolItemMapper kolItems,
      ProductSkuMapper skus,
      ProductSyncStateMapper syncStates,
      ProductCodeGenerator codes,
      CurrentUserContext current,
      ApplicationEventPublisher events) {
    this.products = products;
    this.shops = shops;
    this.kolItems = kolItems;
    this.skus = skus;
    this.syncStates = syncStates;
    this.codes = codes;
    this.current = current;
    this.events = events;
  }

  public PageResult<ProductDTO> page(ProductFilterDTO filter) {
    String keyword = filter.keyword() == null ? "" : filter.keyword().strip();
    String pattern = keyword.isEmpty() ? null : "%" + ProductRules.escapeLike(keyword) + "%";
    String category =
        filter.category() == null || filter.category().isBlank() ? null : filter.category().strip();
    var result =
        products.pageFiltered(
            new Page<>(filter.page(), filter.size()),
            pattern,
            filter.shopId(),
            filter.status(),
            category,
            filter.syncStatus());
    List<Long> ids = result.getRecords().stream().map(ProductDO::getId).toList();
    Map<Long, ShopDO> shopMap = shopMap(result.getRecords().stream().map(ProductDO::getShopId));
    Map<Long, ProductSyncStateDO> states = stateMap(ids);
    Map<Long, Integer> copyTotals = copyTotals(ids);
    return new PageResult<>(
        result.getRecords().stream()
            .map(
                p ->
                    toDto(
                        p,
                        shopMap,
                        states.get(p.getId()),
                        copyTotals.getOrDefault(p.getId(), 0),
                        List.of()))
            .toList(),
        result.getTotal(),
        filter.page(),
        filter.size());
  }

  public ProductDTO get(Long id) {
    ProductDO product = require(id);
    return toDto(
        product,
        shopMap(Stream.of(product.getShopId())),
        syncState(id),
        kolItems.countCurrentByProduct(id),
        skus(id));
  }

  /**
   * Updates editable product fields only (name, category, image, price, rate). Uses a column
   * whitelist so concurrent status changes cannot be overwritten.
   */
  public void update(Long id, EditProductCommand c) {
    ProductDO product = require(id);
    Instant now = Instant.now();
    String imageUrl = ProductRules.blankToNull(c.imageUrl());
    LambdaUpdateWrapper<ProductDO> update =
        new LambdaUpdateWrapper<ProductDO>()
            .eq(ProductDO::getId, id)
            .set(ProductDO::getName, c.name().strip())
            .set(ProductDO::getCategory, ProductRules.blankToNull(c.category()))
            .set(ProductDO::getImageUrl, imageUrl)
            .set(ProductDO::getPrice, c.price())
            .set(ProductDO::getRate, c.rate())
            .set(ProductDO::getUpdateBy, current.id())
            .set(ProductDO::getUpdateTime, now);
    if (!Objects.equals(ProductRules.blankToNull(product.getImageUrl()), imageUrl)) {
      // The refreshed image list no longer matches the edited cover: clear it so the list and the
      // detail fall back to the image address (ADR-041); other edits keep the refreshed list.
      update.set(
          ProductDO::getImages, "[]", "typeHandler=" + JsonbStringTypeHandler.class.getName());
    }
    products.update(null, update);
  }

  /**
   * Puts the product on or off sale and publishes {@link ProductStatusChangedEvent} in this
   * transaction; the link index is registered before commit and applied afterwards (task 06b).
   */
  @Transactional(rollbackFor = Exception.class)
  public void updateStatus(Long id, int status) {
    require(id);
    Instant now = Instant.now();
    products.update(
        null,
        new LambdaUpdateWrapper<ProductDO>()
            .eq(ProductDO::getId, id)
            .set(ProductDO::getStatus, status)
            .set(ProductDO::getUpdateBy, current.id())
            .set(ProductDO::getUpdateTime, now));
    TransactionalEvents.publish(events, new ProductStatusChangedEvent(id));
  }

  ProductDO require(Long id) {
    ProductDO product = products.selectById(id);
    if (product == null) {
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
      List<ProductSkuDTO> skus) {
    ShopDO shop = shops.get(p.getShopId());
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
        state != null && state.getRemoteSnapshot() != null,
        state == null ? NOT_TRACKED : state.getSyncStatus(),
        copyTotal,
        state == null ? 0 : state.getCopyFailed(),
        state == null ? null : state.getLastTaskId(),
        state == null ? null : state.getLastSyncedAt(),
        state == null ? null : state.getLastError(),
        skus,
        p.getCreateTime(),
        p.getUpdateTime());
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
