package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.product.api.ProductInventoryApi;
import com.tcrm.admin.product.api.ProductStatusChangedEvent;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ShopMapper;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.PageResult;
import com.tcrm.admin.shared.TransactionalEvents;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Original product management (task 05 §4.2, §4.4). Who may read or write is declared on the
 * controller with permission codes.
 */
@Service
public class ProductService {
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
  private final ProductMapper products;
  private final ShopMapper shops;
  private final KolItemMapper kolItems;
  private final ProductCodeGenerator codes;
  private final CurrentUserContext current;
  private final ApplicationEventPublisher events;
  private final ProductInventoryApi inventory;

  public ProductService(
      ProductMapper products,
      ShopMapper shops,
      KolItemMapper kolItems,
      ProductCodeGenerator codes,
      CurrentUserContext current,
      ApplicationEventPublisher events,
      ProductInventoryApi inventory) {
    this.products = products;
    this.shops = shops;
    this.kolItems = kolItems;
    this.codes = codes;
    this.current = current;
    this.events = events;
    this.inventory = inventory;
  }

  public PageResult<ProductDTO> page(ProductFilterDTO filter) {
    String keyword = filter.keyword() == null ? "" : filter.keyword().strip();
    String pattern = "%" + ProductRules.escapeLike(keyword) + "%";
    String category =
        filter.category() == null || filter.category().isBlank() ? null : filter.category().strip();
    String name = ProductRules.blankToNull(filter.name());
    String itemId = ProductRules.blankToNull(filter.itemId());
    Long ownerId = current.user().ownScope() ? current.id() : null;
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
            .orderByDesc(ProductDO::getCreateTime, ProductDO::getId);
    if (filter.minSales() != null || filter.maxSales() != null) {
      String sales =
          "COALESCE((SELECT SUM(oi.quantity) "
              + ProductMapper.PAID_SALES_FROM
              + " AND oi.product_id = crm_product.id AND oi.tenant_id = crm_product.tenant_id"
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
    return new PageResult<>(
        result.getRecords().stream()
            .map(p -> toDto(p, shopMap, sales.getOrDefault(p.getId(), 0L)))
            .toList(),
        result.getTotal(),
        filter.page(),
        filter.size());
  }

  private static Instant startOfDay(LocalDate date) {
    return date == null ? null : date.atStartOfDay(BUSINESS_ZONE).toInstant();
  }

  public ProductDTO get(Long id) {
    ProductDO product = require(id);
    return toDto(product, shopMap(Stream.of(product.getShopId())), null);
  }

  public ProductInventoryApi.Inventory inventory(Long id) {
    ProductDO product = require(id);
    return inventory.read(product.getShopId(), product.getWeidianItemId());
  }

  public java.util.List<ProductInventoryApi.DetailBlock> detailBlocks(Long id) {
    ProductDO product = require(id);
    return inventory.detail(product.getShopId(), product.getWeidianItemId());
  }

  @Transactional(rollbackFor = Exception.class)
  public void delete(Long id) {
    ProductDO product = require(id);
    products.lockShopItem(
        ProductRules.shopItemLockKey(product.getShopId(), product.getWeidianItemId()));
    int updated =
        products.update(
            null,
            new LambdaUpdateWrapper<ProductDO>()
                .eq(ProductDO::getId, id)
                .notExists(
                    "SELECT 1 FROM crm_kol_item m WHERE m.product_id = crm_product.id AND m.tenant_id = crm_product.tenant_id")
                .notExists(
                    "SELECT 1 FROM crm_order_item oi WHERE oi.product_id = crm_product.id AND oi.tenant_id = crm_product.tenant_id")
                .set(ProductDO::getStatus, 0)
                .set(ProductDO::getDeleted, true)
                .set(ProductDO::getUpdateBy, current.id())
                .set(ProductDO::getUpdateTime, Instant.now()));
    if (updated == 0) {
      require(id);
      throw new BusinessException(ErrorCode.PRODUCT_IN_USE);
    }
    TransactionalEvents.publish(events, new ProductStatusChangedEvent(id));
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

  static ProductDTO toDto(ProductDO p, Map<Long, ShopDO> shops, Long salesQuantity) {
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
        p.getPrice(),
        p.getPriceCurrency(),
        p.getRate(),
        p.getStatus(),
        p.getCreateTime(),
        p.getUpdateTime(),
        salesQuantity);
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
