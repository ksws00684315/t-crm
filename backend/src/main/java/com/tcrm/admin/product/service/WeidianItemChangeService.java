package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tcrm.admin.product.api.WeidianItemChangeApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.DetailContent;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.mapper.WeidianChangeInboxMapper;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.product.model.WeidianChangeInboxRow;
import com.tcrm.admin.shared.TenantScope;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Handles one Weidian item-change push in the product module (ADR-041 §5 steps 2-6, task 171). The
 * push worker only claims the inbox row and passes its id and company; locating the source product,
 * comparing the baseline, writing the system and creating the task all happen here. Weidian is
 * called outside the transaction and every value comes from that read, never from the message.
 */
@Service
public class WeidianItemChangeService implements WeidianItemChangeApi {
  private static final Logger LOG = LoggerFactory.getLogger(WeidianItemChangeService.class);

  static final String NO_RELEVANT_CHANGE = "NO_RELEVANT_CHANGE";
  static final String COPY_EDITED = "COPY_EDITED";
  static final String UNKNOWN_ITEM = "UNKNOWN_ITEM";
  static final String NOT_SUPPORTED_TYPE = "NOT_SUPPORTED_TYPE";
  static final String NOT_TRACKED = "NOT_TRACKED";

  private static final int CHANGE_EDIT = 2;

  private final WeidianChangeInboxMapper inboxes;
  private final ProductMapper products;
  private final KolItemMapper kolItems;
  private final ProductSyncStateMapper states;
  private final ShopService shops;
  private final WeidianItemSyncApi weidian;
  private final ProductSyncTasks book;
  private final ProductSyncService sync;
  private final ProductService productService;

  public WeidianItemChangeService(
      WeidianChangeInboxMapper inboxes,
      ProductMapper products,
      KolItemMapper kolItems,
      ProductSyncStateMapper states,
      ShopService shops,
      WeidianItemSyncApi weidian,
      ProductSyncService sync,
      ProductSyncTasks book,
      ProductService productService) {
    this.inboxes = inboxes;
    this.products = products;
    this.kolItems = kolItems;
    this.states = states;
    this.shops = shops;
    this.weidian = weidian;
    this.sync = sync;
    this.book = book;
    this.productService = productService;
  }

  @Override
  public ChangeResult handle(long inboxId, long tenantId) {
    return TenantScope.callCompany(tenantId, () -> handleInCompany(inboxId, tenantId));
  }

  private ChangeResult handleInCompany(long inboxId, long tenantId) {
    WeidianChangeInboxRow row = inboxes.selectById(inboxId);
    if (row == null || !Objects.equals(row.getTenantId(), tenantId)) {
      // The row was cleaned up or belongs to another company; nothing to write back.
      return ChangeResult.ignored(UNKNOWN_ITEM);
    }
    boolean deletion = Integer.valueOf(CHANGE_DELETE).equals(row.getChangeType());
    if (!deletion && !Integer.valueOf(CHANGE_EDIT).equals(row.getChangeType())) {
      return ChangeResult.ignored(NOT_SUPPORTED_TYPE);
    }
    if (row.getItemId() == null || row.getItemId().isBlank()) {
      return ChangeResult.ignored(UNKNOWN_ITEM);
    }
    ShopDO shop = shops.findByWeidianId(row.getWeidianShopId());
    if (shop == null) {
      return ChangeResult.ignored(UNKNOWN_ITEM);
    }
    ProductDO product =
        products.selectOne(
            new LambdaQueryWrapper<ProductDO>()
                .eq(ProductDO::getShopId, shop.getId())
                .eq(ProductDO::getWeidianItemId, row.getItemId())
                .last("LIMIT 1"));
    if (product == null || products.outsideRegistry(product.getId())) {
      // A copy edited directly in Weidian is overwritten by the next sync and not processed here.
      KolItemDO copy = kolItems.findCurrentByShopItem(shop.getId(), row.getItemId());
      return ChangeResult.ignored(copy == null ? UNKNOWN_ITEM : COPY_EDITED);
    }
    if (deletion) {
      try {
        // A push alone does not establish that the remote item was deleted.
        if (weidian.probe(product.getShopId(), product.getWeidianItemId()).isPresent()) {
          return ChangeResult.ignored(NO_RELEVANT_CHANGE);
        }
        productService.deleteFromWeidian(product);
        return ChangeResult.done(null);
      } catch (RuntimeException e) {
        return ChangeResult.failed(ProductSyncWorker.message(e));
      }
    }
    ProductSyncStateDO state =
        states.selectOne(
            new LambdaQueryWrapper<ProductSyncStateDO>()
                .eq(ProductSyncStateDO::getProductId, product.getId()));
    if (state == null || state.getRemoteSnapshot() == null) {
      // No baseline: the product does not take part until an operator refreshes it from Weidian.
      return ChangeResult.ignored(NOT_TRACKED);
    }
    if (book.activeTaskId(product.getId()) != null) {
      // Blocks the echo of the system's own Weidian writes (ADR-041 §5 step 3).
      return ChangeResult.deferred();
    }
    if (book.inConflict(state)) {
      // The existing conflict task already holds Weidian's current values; no second task.
      return ChangeResult.ignored(NO_RELEVANT_CHANGE);
    }
    RemoteItem remote;
    List<DetailContent> detail;
    try {
      String knownAttrList = ProductSyncSnapshots.knownAttrList(state.getRemoteSnapshot());
      remote =
          (knownAttrList == null
                  ? weidian.probe(product.getShopId(), product.getWeidianItemId())
                  : weidian.probe(product.getShopId(), product.getWeidianItemId(), knownAttrList))
              .filter(RemoteItem::sellerConfirmed)
              .orElseThrow(() -> new IllegalStateException("微店中找不到该商品"));
      detail = weidian.readDetail(remote).orElse(null);
    } catch (RuntimeException e) {
      return ChangeResult.failed(ProductSyncWorker.message(e));
    }
    if (ProductSyncSnapshots.matchesBaselineIgnoringStock(state.getRemoteSnapshot(), remote)
        && !ProductSyncSnapshots.detailChanged(state.getDetailSnapshot(), detail)) {
      return ChangeResult.ignored(NO_RELEVANT_CHANGE);
    }
    ProductSyncService.ApplyChangeResult applied;
    try {
      applied = sync.applyRemoteChange(product, remote, detail);
    } catch (RuntimeException e) {
      LOG.warn(
          "Weidian change for product {} failed: {}",
          product.getId(),
          e.getClass().getSimpleName());
      return ChangeResult.failed(ProductSyncWorker.message(e));
    }
    return switch (applied.outcome()) {
      case UPDATED -> ChangeResult.done(applied.taskId());
      case NO_CHANGE -> ChangeResult.ignored(NO_RELEVANT_CHANGE);
      case DEFERRED -> ChangeResult.deferred();
      default -> throw new IllegalStateException("unknown apply outcome: " + applied.outcome());
    };
  }
}
