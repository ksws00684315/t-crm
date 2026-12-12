package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.tcrm.admin.product.api.ProductStatusChangedEvent;
import com.tcrm.admin.product.api.WeidianItemCopyApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteSku;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSkuMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.model.JsonbStringTypeHandler;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSkuDO;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.TransactionalEvents;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Source-product synchronisation (ADR-041 §7). This task implements "refresh from Weidian" only:
 * read the item through {@link WeidianItemSyncApi} outside any transaction, then write the
 * synchronised fields, the SKU rows and the sync baseline in one transaction. Creating sync tasks,
 * editing and pushing are later tasks.
 */
@Service
public class ProductSyncService {
  /** Sync status after a refresh: both synced revisions equal the new revision (ADR-041 §3). */
  static final String SYNCED = "SYNCED";

  static final String WEIDIAN_FAILED = "微店接口调用失败";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final ProductMapper products;
  private final ProductSkuMapper skus;
  private final ProductSyncStateMapper states;
  private final KolItemMapper kolItems;
  private final ShopService shops;
  private final WeidianItemCopyApi copies;
  private final WeidianItemSyncApi weidian;
  private final ProductService productService;
  private final CurrentUserContext current;
  private final ApplicationEventPublisher events;
  private final TransactionTemplate tx;

  public ProductSyncService(
      ProductMapper products,
      ProductSkuMapper skus,
      ProductSyncStateMapper states,
      KolItemMapper kolItems,
      ShopService shops,
      WeidianItemCopyApi copies,
      WeidianItemSyncApi weidian,
      ProductService productService,
      CurrentUserContext current,
      ApplicationEventPublisher events,
      TransactionTemplate tx) {
    this.products = products;
    this.skus = skus;
    this.states = states;
    this.kolItems = kolItems;
    this.shops = shops;
    this.copies = copies;
    this.weidian = weidian;
    this.productService = productService;
    this.current = current;
    this.events = events;
    this.tx = tx;
  }

  /**
   * Reads the source product from Weidian and writes it into the system (ADR-041 §7). The Weidian
   * call happens outside the transaction; the write and the baseline happen in one.
   *
   * @return the refreshed detail
   * @throws BusinessException 404 when the product is not in the current company, 422 {@code
   *     SHOP_DISABLED} / {@code WEIDIAN_SHOP_NOT_AUTHORIZED} / {@code PRODUCT_REMOTE_NOT_FOUND},
   *     502 {@code WEIDIAN_API_FAILED} for any other Weidian failure
   */
  public ProductDTO refresh(Long id) {
    ProductDO product = products.selectById(id);
    if (product == null) {
      throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
    }
    shops.requireEnabled(product.getShopId());
    if (!copies.isShopAuthorized(product.getShopId())) {
      throw new BusinessException(ErrorCode.WEIDIAN_SHOP_NOT_AUTHORIZED);
    }
    RemoteItem remote = read(product);
    tx.executeWithoutResult(status -> write(product, remote));
    return productService.get(id);
  }

  private RemoteItem read(ProductDO product) {
    try {
      return weidian
          .probe(product.getShopId(), product.getWeidianItemId())
          // Weidian answers item.get for other sellers' items too (task 137); such a snapshot
          // must not be written into this company's product.
          .filter(RemoteItem::sellerConfirmed)
          .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCT_REMOTE_NOT_FOUND));
    } catch (BusinessException e) {
      throw e;
    } catch (RuntimeException e) {
      // The port rethrows Weidian API and transport failures unchanged; both are 502 here.
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED, WEIDIAN_FAILED, null);
    }
  }

  private void write(ProductDO product, RemoteItem remote) {
    Instant now = Instant.now();
    Long actor = current.id();
    List<String> images = remote.images() == null ? List.of() : remote.images();
    List<RemoteSku> remoteSkus = remote.skus() == null ? List.of() : remote.skus();
    BigDecimal price = effectivePrice(remote, remoteSkus);
    Integer stock = remoteSkus.isEmpty() ? remote.stock() : null;
    Integer status = remote.onSale() == null ? null : remote.onSale() ? 1 : 0;
    boolean statusChanged = status != null && !status.equals(product.getStatus());

    updateProduct(product, remote, images, price, stock, status, actor, now);
    replaceSkus(product, remoteSkus, now);
    saveState(product, remote, images, price, stock, status, remoteSkus, now);
    if (statusChanged) {
      TransactionalEvents.publish(events, new ProductStatusChangedEvent(product.getId()));
    }
  }

  /**
   * Writes the read fields that are present. A field Weidian did not return is left unchanged
   * instead of failing (ADR-041 §9 row 3). A product with SKUs keeps {@code stock} empty because
   * the stock lives on the SKU rows.
   */
  private void updateProduct(
      ProductDO product,
      RemoteItem remote,
      List<String> images,
      BigDecimal price,
      Integer stock,
      Integer status,
      Long actor,
      Instant now) {
    boolean hasName = remote.name() != null && !remote.name().isBlank();
    boolean hasImages = !images.isEmpty();
    boolean hasStock = !(remote.skus() == null || remote.skus().isEmpty()) || stock != null;
    if (!hasName && !hasImages && price == null && !hasStock && status == null) {
      return;
    }
    LambdaUpdateWrapper<ProductDO> update =
        new LambdaUpdateWrapper<ProductDO>().eq(ProductDO::getId, product.getId());
    if (hasName) {
      update.set(ProductDO::getName, remote.name().strip());
    }
    if (hasImages) {
      update.set(
          ProductDO::getImages,
          JSON.writeValueAsString(images),
          "typeHandler=" + JsonbStringTypeHandler.class.getName());
      update.set(ProductDO::getImageUrl, images.getFirst());
    }
    if (price != null) {
      update.set(ProductDO::getPrice, price);
    }
    if (remote.skus() != null && !remote.skus().isEmpty()) {
      update.set(ProductDO::getStock, null);
    } else if (stock != null) {
      update.set(ProductDO::getStock, stock);
    }
    if (status != null) {
      update.set(ProductDO::getStatus, status);
    }
    update.set(ProductDO::getUpdateBy, actor).set(ProductDO::getUpdateTime, now);
    products.update(null, update);
  }

  /** Lowest SKU price, the same rule as {@code WeidianItemCopyService.itemPrice}. */
  private static BigDecimal effectivePrice(RemoteItem remote, List<RemoteSku> remoteSkus) {
    if (remote.price() != null) {
      return remote.price();
    }
    BigDecimal lowest = null;
    for (RemoteSku sku : remoteSkus) {
      if (sku.price() != null && (lowest == null || sku.price().compareTo(lowest) < 0)) {
        lowest = sku.price();
      }
    }
    return lowest;
  }

  /**
   * Replaces the SKU rows of the product with the read ones, matched by {@code attr_key}. A SKU
   * whose combination cannot be keyed or stored, or whose price/stock was not read, is left out:
   * its existing row stays as it was rather than being deleted or written with invented values.
   *
   * <p>When any read SKU cannot be keyed because Weidian did not return every attribute of its
   * combination (ADR-041 §9 row 3), the read result is incomplete and nothing is deleted: a
   * truncated key would otherwise delete the real rows and write incomplete ones.
   */
  private void replaceSkus(ProductDO product, List<RemoteSku> remoteSkus, Instant now) {
    List<ProductSkuDO> existing =
        skus.selectList(
            new LambdaQueryWrapper<ProductSkuDO>().eq(ProductSkuDO::getProductId, product.getId()));
    Map<String, ProductSkuDO> byKey = new HashMap<>();
    for (ProductSkuDO row : existing) {
      byKey.putIfAbsent(row.getAttrKey(), row);
    }
    Set<String> seen = new HashSet<>();
    boolean complete = true;
    int sort = 0;
    for (RemoteSku sku : remoteSkus) {
      String key = ProductSkuKey.of(sku.attributes());
      if (key.isEmpty() || key.length() > ProductSkuKey.MAX_LENGTH || !resolved(sku)) {
        complete = false;
        continue;
      }
      seen.add(key);
      if (sku.price() == null || sku.stock() == null) {
        continue;
      }
      String attrValues = ProductSkuKey.attrValuesJson(sku.attributes());
      ProductSkuDO row = byKey.get(key);
      if (row == null) {
        row = new ProductSkuDO();
        row.setTenantId(product.getTenantId());
        row.setProductId(product.getId());
        row.setAttrKey(key);
        row.setCreateTime(now);
        row.setUpdateTime(now);
        row.setAttrValues(attrValues);
        row.setPrice(sku.price());
        row.setStock(sku.stock());
        row.setSort(sort);
        skus.insert(row);
      } else {
        row.setAttrValues(attrValues);
        row.setPrice(sku.price());
        row.setStock(sku.stock());
        row.setSort(sort);
        row.setUpdateTime(now);
        skus.updateById(row);
      }
      sort++;
    }
    if (!complete) {
      return;
    }
    for (ProductSkuDO row : existing) {
      if (!seen.contains(row.getAttrKey())) {
        skus.deleteById(row.getId());
      }
    }
  }

  /** True when every attribute id of the combination resolved to a name and value. */
  private static boolean resolved(RemoteSku sku) {
    return sku.attributeIds() != null
        && sku.attributes() != null
        && sku.attributes().size() == sku.attributeIds().size();
  }

  /**
   * Writes the baseline: revision plus one, both synced revisions equal to it, the read values as
   * {@code remote_snapshot}, status {@code SYNCED}. The row is created on the first refresh.
   */
  private void saveState(
      ProductDO product,
      RemoteItem remote,
      List<String> images,
      BigDecimal price,
      Integer stock,
      Integer status,
      List<RemoteSku> remoteSkus,
      Instant now) {
    ProductSyncStateDO state =
        states.selectOne(
            new LambdaQueryWrapper<ProductSyncStateDO>()
                .eq(ProductSyncStateDO::getProductId, product.getId()));
    boolean created = state == null;
    if (created) {
      state = new ProductSyncStateDO();
      state.setTenantId(product.getTenantId());
      state.setProductId(product.getId());
      state.setCreateTime(now);
      state.setCopyFailed(0);
    }
    long revision = created ? 1 : state.getRevision() + 1;
    state.setRevision(revision);
    state.setSourceSyncedRevision(revision);
    state.setCopySyncedRevision(revision);
    state.setRemoteSnapshot(snapshot(remote, images, price, stock, status, remoteSkus));
    state.setSyncStatus(SYNCED);
    state.setCopyTotal(kolItems.countCurrentByProduct(product.getId()));
    state.setLastSyncedAt(now);
    state.setLastError(null);
    state.setUpdateTime(now);
    if (created) {
      states.insert(state);
    } else {
      states.updateById(state);
    }
  }

  /**
   * The baseline object: the synchronised fields exactly as confirmed from Weidian, with the same
   * price and stock rules that are written to the product, so a later comparison sees only Weidian
   * changes.
   */
  private static String snapshot(
      RemoteItem remote,
      List<String> images,
      BigDecimal price,
      Integer stock,
      Integer status,
      List<RemoteSku> remoteSkus) {
    List<SkuSnapshot> skuSnapshots = new ArrayList<>();
    for (RemoteSku sku : remoteSkus) {
      List<ItemAttribute> attributes = sku.attributes();
      skuSnapshots.add(
          new SkuSnapshot(
              ProductSkuKey.of(attributes),
              ProductSkuKey.attrValues(attributes),
              ProductRules.priceText(sku.price()),
              sku.stock()));
    }
    return JSON.writeValueAsString(
        new Snapshot(
            remote.name(), images, ProductRules.priceText(price), stock, status, skuSnapshots));
  }

  /**
   * Baseline of the synchronised fields of one source product (ADR-041 §2, {@code
   * remote_snapshot}).
   */
  record Snapshot(
      String name,
      List<String> images,
      String price,
      Integer stock,
      Integer status,
      List<SkuSnapshot> skus) {}

  /** One SKU inside the baseline; {@code attrKey} is the matching key (design §5.2). */
  record SkuSnapshot(
      String attrKey, List<ProductSkuDTO.AttrValue> attrValues, String price, Integer stock) {}
}
