package com.tcrm.admin.product.service;

import static com.tcrm.admin.product.service.MappingImportColumn.KOL_CODE;
import static com.tcrm.admin.product.service.MappingImportColumn.PRODUCT_CODE;
import static com.tcrm.admin.product.service.MappingImportColumn.SHOP_ID;
import static com.tcrm.admin.product.service.MappingImportColumn.WEIDIAN_ITEM_ID;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.tcrm.admin.kol.api.KolApi;
import com.tcrm.admin.kol.api.KolRefDTO;
import com.tcrm.admin.product.api.KolItemChangedEvent;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.shared.TransactionalEvents;
import com.tcrm.admin.task.api.ImportReason;
import com.tcrm.admin.task.api.ImportRowProcessor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Imports kol item mappings (task 05 §4.3): one transaction per row; identical current mapping is
 * idempotent; replacing the exclusive item closes the old row then inserts.
 */
class MappingImportProcessor implements ImportRowProcessor {
  static final String SHOP_REQUIRED = "import.mapping.error.shop-required";
  static final String SHOP_FORMAT = "import.mapping.error.shop-format";
  static final String SHOP_MISSING = "import.mapping.error.shop-missing";
  static final String ITEM_REQUIRED = "import.mapping.error.item-required";
  static final String ITEM_FORMAT = "import.mapping.error.item-format";
  static final String ITEM_DUPLICATE = "import.mapping.error.item-duplicate";
  static final String KOL_REQUIRED = "import.mapping.error.kol-required";
  static final String KOL_MISSING = "import.mapping.error.kol-missing";
  static final String PRODUCT_REQUIRED = "import.mapping.error.product-required";
  static final String PRODUCT_MISSING = "import.mapping.error.product-missing";
  static final String PAIR_DUPLICATE = "import.mapping.error.pair-duplicate";
  static final String IS_ORIGINAL = "import.mapping.error.is-original";
  static final String OCCUPIED = "import.mapping.error.occupied";
  static final String CONFLICT = "import.mapping.error.conflict";

  private final Long actorId;
  private final ShopService shops;
  private final ProductService products;
  private final KolItemMapper items;
  private final ProductMapper productMapper;
  private final KolApi kols;
  private final TransactionTemplate tx;
  private final ApplicationEventPublisher events;
  private final Set<String> seenExclusive = new HashSet<>();
  private final Set<String> seenPairs = new HashSet<>();

  MappingImportProcessor(
      Long actorId,
      ShopService shops,
      ProductService products,
      KolItemMapper items,
      ProductMapper productMapper,
      KolApi kols,
      TransactionTemplate tx,
      ApplicationEventPublisher events) {
    this.actorId = actorId;
    this.shops = shops;
    this.products = products;
    this.items = items;
    this.productMapper = productMapper;
    this.kols = kols;
    this.tx = tx;
    this.events = events;
  }

  @Override
  public List<ImportReason> process(List<String> row) {
    List<ImportReason> errors = new ArrayList<>();
    String shopWeidian = SHOP_ID.of(row);
    ShopDO shop = null;
    if (shopWeidian.isEmpty()) {
      errors.add(ImportReason.of(SHOP_REQUIRED));
    } else if (!ProductRules.isWeidianId(shopWeidian)) {
      errors.add(ImportReason.of(SHOP_FORMAT));
    } else {
      shop = shops.findEnabledByWeidianId(shopWeidian);
      if (shop == null) {
        errors.add(ImportReason.of(SHOP_MISSING));
      }
    }
    String exclusiveId = WEIDIAN_ITEM_ID.of(row);
    if (exclusiveId.isEmpty()) {
      errors.add(ImportReason.of(ITEM_REQUIRED));
    } else if (!ProductRules.isWeidianId(exclusiveId)) {
      errors.add(ImportReason.of(ITEM_FORMAT));
    } else if (shop != null && !seenExclusive.add(shop.getId() + ":" + exclusiveId)) {
      errors.add(ImportReason.of(ITEM_DUPLICATE));
    }
    String kolCode = KOL_CODE.of(row).toUpperCase(Locale.ROOT);
    KolRefDTO kol = null;
    if (kolCode.isEmpty()) {
      errors.add(ImportReason.of(KOL_REQUIRED));
    } else {
      kol = kols.getByCode(kolCode);
      if (kol == null || !kol.enabled()) {
        errors.add(ImportReason.of(KOL_MISSING));
      }
    }
    String productCode = PRODUCT_CODE.of(row).toUpperCase(Locale.ROOT);
    ProductDO product = null;
    if (productCode.isEmpty()) {
      errors.add(ImportReason.of(PRODUCT_REQUIRED));
    } else {
      product = products.findByCode(productCode);
      if (product == null) {
        errors.add(ImportReason.of(PRODUCT_MISSING));
      }
    }
    if (kol != null && product != null && !seenPairs.add(kol.id() + ":" + product.getId())) {
      errors.add(ImportReason.of(PAIR_DUPLICATE));
    }
    if (!errors.isEmpty() || shop == null || kol == null || product == null) {
      return errors;
    }
    if (!ProductRules.isWeidianId(exclusiveId)) {
      return errors;
    }
    // Exclusive item must not be an original product.
    if (productMapper.existsAliveShopItem(shop.getId(), exclusiveId)) {
      return List.of(ImportReason.of(IS_ORIGINAL));
    }
    try {
      return apply(shop, exclusiveId, kol, product);
    } catch (DuplicateKeyException e) {
      return List.of(ImportReason.of(CONFLICT));
    }
  }

  private List<ImportReason> apply(
      ShopDO shop, String exclusiveId, KolRefDTO kol, ProductDO product) {
    Instant now = Instant.now();
    KolItemDO byExclusive = items.findCurrentByShopItem(shop.getId(), exclusiveId);
    if (byExclusive != null) {
      if (byExclusive.getKolId().equals(kol.id())
          && byExclusive.getProductId().equals(product.getId())) {
        // Identical current mapping: idempotent success.
        return List.of();
      }
      KolRefDTO owner =
          kols.listByIds(List.of(byExclusive.getKolId())).stream().findFirst().orElse(null);
      ProductDO occupiedProduct = productMapper.selectById(byExclusive.getProductId());
      String ownerCode = owner == null ? "?" : owner.kolCode();
      String occupiedCode = occupiedProduct == null ? "?" : occupiedProduct.getProductCode();
      return List.of(ImportReason.of(OCCUPIED, ownerCode, occupiedCode));
    }
    KolItemDO byPair = items.findCurrentByKolProduct(kol.id(), product.getId());
    try {
      tx.executeWithoutResult(
          status -> {
            // Lock the live KOL row before shop-item advisory locks to serialize with cleanup
            // and creator deletion and avoid lock-order inversion (ADR-043).
            if (!kols.lockKol(kol.id())) {
              throw new KolMissingClaim();
            }
            productMapper.lockShopItem(ProductRules.shopItemLockKey(shop.getId(), exclusiveId));
            // Recheck after the lock and before closing a previous mapping, so a collision writes
            // nothing.
            if (productMapper.existsAliveShopItem(shop.getId(), exclusiveId)) {
              throw new OriginalProductClaim();
            }
            if (byPair != null) {
              // Replace exclusive item: close old then insert (same transaction).
              items.update(
                  null,
                  new LambdaUpdateWrapper<KolItemDO>()
                      .eq(KolItemDO::getId, byPair.getId())
                      .set(KolItemDO::getValidTo, now)
                      .set(KolItemDO::getUpdateBy, actorId)
                      .set(KolItemDO::getUpdateTime, now));
            }
            KolItemDO neu = new KolItemDO();
            neu.setKolId(kol.id());
            neu.setProductId(product.getId());
            neu.setShopId(shop.getId());
            neu.setWeidianItemId(exclusiveId);
            neu.setValidFrom(now);
            neu.setCreateBy(actorId);
            neu.setUpdateBy(actorId);
            KolItemCodes.insertNew(items, neu);
            // Registered in this transaction and applied to the link index afterwards (task 06b).
            TransactionalEvents.publish(events, new KolItemChangedEvent(kol.id(), product.getId()));
          });
    } catch (OriginalProductClaim claimed) {
      return List.of(ImportReason.of(IS_ORIGINAL));
    } catch (KolMissingClaim missing) {
      return List.of(ImportReason.of(KOL_MISSING));
    }
    return List.of();
  }

  /** Signals that the shop item became an original product after the advisory lock was taken. */
  private static final class OriginalProductClaim extends RuntimeException {}

  /** Signals that the KOL was soft-deleted before the row lock inside the write transaction. */
  private static final class KolMissingClaim extends RuntimeException {}
}
