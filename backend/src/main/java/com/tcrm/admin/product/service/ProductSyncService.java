package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.tcrm.admin.product.api.ProductStatusChangedEvent;
import com.tcrm.admin.product.api.WeidianItemCopyApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.DetailContent;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteSku;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSkuMapper;
import com.tcrm.admin.product.mapper.ProductSyncStateMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskMapper;
import com.tcrm.admin.product.model.JsonbStringTypeHandler;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSkuDO;
import com.tcrm.admin.product.model.ProductSyncStateDO;
import com.tcrm.admin.product.model.ProductSyncTaskDO;
import com.tcrm.admin.product.model.ProductSyncTaskItemDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.TransactionalEvents;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Source-product synchronisation (ADR-041 §3, §4, §6, §7). Reading Weidian and pushing it happen in
 * the caller's transaction only after the Weidian call returned; task creation, the revision guard
 * and the worker's bookkeeping run under the product's sync-state row lock.
 */
@Service
public class ProductSyncService {
  static final String WEIDIAN_FAILED = "微店接口调用失败";
  static final String WEIDIAN_MISSING = "微店中找不到该商品";
  static final String CONFLICT_FOUND = "检测到双向冲突，等待运营处理";
  static final String DECISION_INVALID = "决定只能是 SYSTEM 或 WEIDIAN";
  static final String STOCK_UNSUPPORTED = "有型号商品的库存按型号维护";
  static final String SKUS_NOT_ALLOWED = "无型号商品不能提交型号";
  static final String STOCK_REQUIRED = "无型号商品必须填写库存";
  static final String SKUS_REQUIRED = "有型号商品必须提交非空型号列表";
  static final String SKU_UNKNOWN = "型号不属于该商品";
  static final String SKU_DUPLICATE = "型号重复";
  static final String SKU_SHAPE_INVALID = "型号行必须且只能包含 id 或 attrValues 之一";
  static final String SKU_ATTR_REQUIRED = "新增型号必须填写属性值";
  static final String SKU_ATTR_MISSING = "新增型号的属性名和属性值不能为空";
  static final String SKU_ATTR_COUNT = "新增型号的属性数量必须与现有型号一致";
  static final String SKU_ATTR_NAMES = "同一请求中新增型号的属性名集合必须一致";
  static final String SKU_ATTR_DUPLICATE = "同一型号不能重复包含同一属性名";
  static final String SKU_KEY_TOO_LONG = "型号属性组合超过 200 个字符";
  static final String SKU_TOO_MANY = "型号总数不能超过 500";
  static final String SKU_PRICE_INVALID = "型号价格必须大于等于 0";
  static final String SKU_STOCK_INVALID = "型号库存必须是大于等于 0 的整数";
  static final int MAX_SKUS = 500;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final ProductCodeGenerator codes;
  private final ProductMapper products;
  private final ProductSkuMapper skus;
  private final ProductSyncStateMapper states;
  private final ProductSyncTaskMapper tasks;
  private final ProductSyncTaskItemMapper taskItems;
  private final KolItemMapper kolItems;
  private final ProductSyncTasks taskBook;
  private final ShopService shops;
  private final WeidianItemCopyApi copies;
  private final WeidianItemSyncApi weidian;
  private final ProductService productService;
  private final CurrentUserContext current;
  private final ApplicationEventPublisher events;
  private final TransactionTemplate tx;

  public ProductSyncService(
      ProductCodeGenerator codes,
      ProductMapper products,
      ProductSkuMapper skus,
      ProductSyncStateMapper states,
      ProductSyncTaskMapper tasks,
      ProductSyncTaskItemMapper taskItems,
      KolItemMapper kolItems,
      ProductSyncTasks taskBook,
      ShopService shops,
      WeidianItemCopyApi copies,
      WeidianItemSyncApi weidian,
      ProductService productService,
      CurrentUserContext current,
      ApplicationEventPublisher events,
      TransactionTemplate tx) {
    this.codes = codes;
    this.products = products;
    this.skus = skus;
    this.states = states;
    this.tasks = tasks;
    this.taskItems = taskItems;
    this.kolItems = kolItems;
    this.taskBook = taskBook;
    this.shops = shops;
    this.copies = copies;
    this.weidian = weidian;
    this.productService = productService;
    this.current = current;
    this.events = events;
    this.tx = tx;
  }

  /** Import one seller-owned item without publishing or updating an existing listing. */
  public Long addSource(Long shopId, String itemId) {
    ProductDO product = new ProductDO();
    product.setShopId(shopId);
    product.setWeidianItemId(itemId);
    ShopDO shop = requireShop(product);
    boolean managed = products.registryEnabled();
    if (managed && !Boolean.TRUE.equals(shop.getSource())) {
      throw new BusinessException(
          ErrorCode.COMMON_VALIDATION_FAILED, ProductLinkMessages.SOURCE_NOT_SOURCE_SHOP, null);
    }
    requireNewSource(shopId, itemId);
    RemoteItem remote = read(product, null);
    BigDecimal price = ProductSyncSnapshots.effectivePrice(remote);
    Integer status = ProductSyncSnapshots.status(remote);
    if (remote.shopId() != shopId
        || !itemId.equals(remote.itemId())
        || remote.name() == null
        || remote.name().isBlank()
        || price == null
        || status == null) {
      throw new BusinessException(
          ErrorCode.WEIDIAN_API_FAILED, ProductLinkMessages.SOURCE_INCOMPLETE, null);
    }
    List<DetailContent> detail = readDetail(remote);
    Long actor = current.id();
    return tx.execute(
        transaction -> {
          products.lockShopItem(ProductRules.shopItemLockKey(shopId, itemId));
          requireNewSource(shopId, itemId);
          product.setProductCode(codes.next());
          product.setName(remote.name());
          product.setPrice(price);
          product.setPriceCurrency("CNY");
          product.setStatus(status);
          product.setCreateBy(actor);
          product.setUpdateBy(actor);
          product.setDeleted(false);
          try {
            if (managed && !products.listedMother(shopId, itemId)) {
              products.registerMother(shop.getTenantId(), shopId, itemId);
            }
            products.insert(product);
          } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PRODUCT_WEIDIAN_ID_EXISTS);
          }
          refreshInTx(product.getId(), remote, detail);
          return product.getId();
        });
  }

  private void requireNewSource(Long shopId, String itemId) {
    if (products.existsAliveShopItem(shopId, itemId)
        || products.findDeletedShopItemId(shopId, itemId) != null) {
      throw new BusinessException(ErrorCode.PRODUCT_WEIDIAN_ID_EXISTS);
    }
    if (kolItems.existsCurrentShopItem(shopId, itemId)) {
      throw new BusinessException(ErrorCode.PRODUCT_IS_EXCLUSIVE_ITEM);
    }
  }

  /**
   * Reads the source product from Weidian and writes it into the system (ADR-041 §7). The Weidian
   * call happens outside the transaction; the write, the baseline and the copy task happen in one.
   * Copies get a task only when a synchronised field changed.
   *
   * @return the refreshed detail
   * @throws BusinessException 404 when the product is not in the current company, 409 {@code
   *     PRODUCT_SYNC_RUNNING} while a task is unfinished, 422 {@code SHOP_DISABLED} / {@code
   *     WEIDIAN_SHOP_NOT_AUTHORIZED} / {@code PRODUCT_REMOTE_NOT_FOUND}, 502 {@code
   *     WEIDIAN_API_FAILED} for any other Weidian failure
   */
  public ProductDTO refresh(Long id) {
    ProductDO product = require(id);
    taskBook.requireNoActiveTask(id);
    requireShop(product);
    ProductSyncStateDO current =
        states.selectOne(
            new LambdaQueryWrapper<ProductSyncStateDO>()
                .eq(ProductSyncStateDO::getProductId, product.getId()));
    RemoteItem remote =
        read(
            product,
            ProductSyncSnapshots.knownAttrList(
                current == null ? null : current.getRemoteSnapshot()));
    List<DetailContent> detail = readDetail(remote);
    tx.executeWithoutResult(status -> refreshInTx(id, remote, detail));
    return productService.get(id);
  }

  /**
   * Saves an operator edit and creates the sync task in the same transaction (ADR-041 §4 step 2).
   * The revision is checked by a conditional update, never by reading it first. Only a change to a
   * synchronised field bumps the revision and creates a task; a category or rate edit does not.
   */
  public void edit(Long id, EditProductCommand c) {
    tx.executeWithoutResult(
        status -> {
          ProductDO product = products.selectById(id);
          if (product == null || products.outsideRegistry(product.getId())) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
          }
          ProductSyncStateDO state = states.lockByProduct(id);
          requireBaseline(state);
          // Decisions use the row read under the state lock, not the value from before it.
          ProductDO locked = products.selectById(id);
          if (locked == null) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
          }
          List<ProductSkuDO> skuRows = skuRows(id);
          validateEdit(locked, skuRows, c);
          Instant now = Instant.now();
          List<String> changedFields = editedFields(locked, skuRows, c);
          boolean syncChanged = !changedFields.isEmpty();
          long revision = state.getRevision();
          LambdaUpdateWrapper<ProductSyncStateDO> guard =
              new LambdaUpdateWrapper<ProductSyncStateDO>()
                  .eq(ProductSyncStateDO::getProductId, id)
                  .eq(ProductSyncStateDO::getRevision, c.expectedRevision())
                  .set(ProductSyncStateDO::getRevision, syncChanged ? revision + 1 : revision)
                  .set(ProductSyncStateDO::getUpdateTime, now);
          if (states.update(null, guard) != 1) {
            throw new BusinessException(ErrorCode.PRODUCT_REVISION_CONFLICT);
          }
          var before = snapshot(locked, skuRows, null);
          writeEdit(locked, skuRows, c, now);
          if (!syncChanged) {
            return;
          }
          recordUpdate(
              locked, revision + 1, ProductSyncTasks.SYSTEM_EDIT, changedFields, now, before, null);
          state.setRevision(revision + 1);
          taskBook.createForRevision(locked, state, revision + 1, ProductSyncTasks.SYSTEM_EDIT);
        });
  }

  /** On/off sale also synchronises the source item and every valid copy (ADR-041 §4 step 2). */
  public void updateStatus(Long id, int newStatus) {
    tx.executeWithoutResult(
        status -> {
          ProductDO product = products.selectById(id);
          if (product == null || products.outsideRegistry(product.getId())) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
          }
          ProductSyncStateDO state = states.lockByProduct(id);
          // Status is pushed through weidian.item.onSale, so an incomplete model baseline still
          // allows it; editing and full pushes stay blocked (ADR-041 §6, issue #370).
          requireBaselineRow(state);
          // The change decision uses the row read under the state lock.
          ProductDO locked = products.selectById(id);
          if (locked == null) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
          }
          Instant now = Instant.now();
          boolean changed = !Objects.equals(locked.getStatus(), newStatus);
          if (changed) {
            long revision = state.getRevision() + 1;
            states.update(
                null,
                new LambdaUpdateWrapper<ProductSyncStateDO>()
                    .eq(ProductSyncStateDO::getProductId, id)
                    .eq(ProductSyncStateDO::getRevision, state.getRevision())
                    .set(ProductSyncStateDO::getRevision, revision)
                    .set(ProductSyncStateDO::getUpdateTime, now));
            products.update(
                null,
                new LambdaUpdateWrapper<ProductDO>()
                    .eq(ProductDO::getId, id)
                    .set(ProductDO::getStatus, newStatus)
                    .set(ProductDO::getUpdateBy, current.id())
                    .set(ProductDO::getUpdateTime, now));
            recordUpdate(
                locked,
                revision,
                ProductSyncTasks.SYSTEM_EDIT,
                List.of(newStatus == 1 ? "onSale" : "offSale"),
                now,
                snapshot(locked, List.of(), null),
                null);
            state.setRevision(revision);
            taskBook.createForRevision(locked, state, revision, ProductSyncTasks.SYSTEM_EDIT);
            TransactionalEvents.publish(events, new ProductStatusChangedEvent(id));
          }
        });
  }

  /**
   * Pushes the system values to the source item and every valid copy right away (ADR-041 §7).
   * Requires a baseline and no unfinished task.
   */
  public void manualSync(Long id) {
    ProductDO product = require(id);
    tx.executeWithoutResult(
        status -> {
          ProductSyncStateDO state = states.lockByProduct(id);
          requireBaseline(state);
          taskBook.requireNoActiveTask(id);
          if (taskBook.inConflict(state)) {
            // A conflict waits for the operator's decision; nothing may be pushed until then.
            throw new BusinessException(ErrorCode.COMMON_CONFLICT);
          }
          List<KolItemDO> copies = taskBook.currentCopies(id);
          taskBook.create(product, state.getRevision(), ProductSyncTasks.MANUAL, true, copies);
        });
  }

  /**
   * Retries a failed or partly failed task: a new task contains the targets of its failed and
   * skipped details, or every target when the revision moved on since (ADR-041 §7).
   */
  public void retry(Long taskId) {
    retry(taskId, false);
  }

  public void retryFailedCopies(Long taskId) {
    retry(taskId, true);
  }

  private void retry(Long taskId, boolean failedCopiesOnly) {
    tx.executeWithoutResult(
        status -> {
          ProductSyncTaskDO task = tasks.selectById(taskId);
          if (task == null) {
            throw new BusinessException(ErrorCode.COMMON_NOT_FOUND);
          }
          if (!ProductSyncTasks.TASK_PARTIAL_FAILED.equals(task.getStatus())
              && !ProductSyncTasks.TASK_FAILED.equals(task.getStatus())) {
            throw new BusinessException(ErrorCode.COMMON_CONFLICT);
          }
          ProductDO product = products.selectById(task.getProductId());
          if (product == null || products.outsideRegistry(product.getId())) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
          }
          ProductSyncStateDO state = states.lockByProduct(product.getId());
          requireBaseline(state);
          taskBook.requireNoActiveTask(product.getId());
          long revision = state.getRevision();
          if (!failedCopiesOnly && revision > task.getBasedOnRevision()) {
            taskBook.create(
                product,
                revision,
                ProductSyncTasks.MANUAL,
                true,
                taskBook.currentCopies(product.getId()));
            return;
          }
          List<ProductSyncTaskItemDO> details = taskItems.listByTask(taskId);
          boolean source =
              !failedCopiesOnly
                  && details.stream()
                      .anyMatch(
                          row ->
                              ProductSyncTasks.SOURCE.equals(row.getTargetType())
                                  && ProductSyncTasks.ITEM_FAILED.equals(row.getStatus()));
          Set<Long> retried = new HashSet<>();
          for (ProductSyncTaskItemDO row : details) {
            if (ProductSyncTasks.COPY.equals(row.getTargetType())
                && (ProductSyncTasks.ITEM_FAILED.equals(row.getStatus())
                    || (!failedCopiesOnly && ProductSyncTasks.ITEM_SKIPPED.equals(row.getStatus())))
                && row.getKolItemId() != null) {
              retried.add(row.getKolItemId());
            }
          }
          List<KolItemDO> copies =
              taskBook.currentCopies(product.getId()).stream()
                  .filter(copy -> retried.contains(copy.getId()))
                  .toList();
          if (!source && copies.isEmpty()) {
            throw new BusinessException(ErrorCode.COMMON_CONFLICT);
          }
          taskBook.create(
              product,
              revision,
              ProductSyncTasks.DETAIL_CHANGE.equals(task.getTriggerType())
                  ? ProductSyncTasks.DETAIL_CHANGE
                  : ProductSyncTasks.MANUAL,
              source,
              copies);
        });
  }

  /**
   * Applies the operator's conflict decision (ADR-041 §6). {@code SYSTEM} re-reads Weidian into the
   * baseline and pushes the system values without touching {@code source_synced_revision}; {@code
   * WEIDIAN} is the same as a refresh.
   */
  public void resolveConflict(Long id, String decision) {
    ProductDO product = require(id);
    if (!"SYSTEM".equals(decision) && !"WEIDIAN".equals(decision)) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, DECISION_INVALID, null);
    }
    // Both decisions must be refused before any Weidian call when there is no conflict to resolve.
    ProductSyncStateDO current =
        states.selectOne(
            new LambdaQueryWrapper<ProductSyncStateDO>()
                .eq(ProductSyncStateDO::getProductId, product.getId()));
    if (current == null || !taskBook.inConflict(current)) {
      throw new BusinessException(ErrorCode.PRODUCT_SYNC_NOT_IN_CONFLICT);
    }
    if ("SYSTEM".equals(decision)) {
      requireBaseline(current);
      resolveWithSystem(product, current);
      return;
    }
    requireShop(product);
    RemoteItem remote =
        read(product, ProductSyncSnapshots.knownAttrList(current.getRemoteSnapshot()));
    List<DetailContent> detail = readDetail(remote);
    tx.executeWithoutResult(status -> refreshInTx(id, remote, detail));
  }

  private void resolveWithSystem(ProductDO product, ProductSyncStateDO current) {
    requireShop(product);
    RemoteItem remote =
        read(product, ProductSyncSnapshots.knownAttrList(current.getRemoteSnapshot()));
    String snapshot = ProductSyncSnapshots.of(remote, skuRows(product.getId()));
    tx.executeWithoutResult(
        status -> {
          ProductSyncStateDO state = states.lockByProduct(product.getId());
          if (!taskBook.inConflict(state)) {
            throw new BusinessException(ErrorCode.PRODUCT_SYNC_NOT_IN_CONFLICT);
          }
          Instant now = Instant.now();
          states.update(
              null,
              new LambdaUpdateWrapper<ProductSyncStateDO>()
                  .eq(ProductSyncStateDO::getProductId, product.getId())
                  .set(
                      ProductSyncStateDO::getRemoteSnapshot,
                      snapshot,
                      "typeHandler=" + JsonbStringTypeHandler.class.getName())
                  .set(ProductSyncStateDO::getSyncStatus, ProductSyncTasks.PENDING)
                  .set(ProductSyncStateDO::getUpdateTime, now));
          state.setRemoteSnapshot(snapshot);
          state.setSyncStatus(ProductSyncTasks.PENDING);
          Optional<Long> created =
              taskBook.createForRevision(
                  product, state, state.getRevision(), ProductSyncTasks.MANUAL);
          if (created.isEmpty()
              && state.getSourceSyncedRevision() >= state.getRevision()
              && state.getCopySyncedRevision() >= state.getRevision()) {
            states.update(
                null,
                new LambdaUpdateWrapper<ProductSyncStateDO>()
                    .eq(ProductSyncStateDO::getProductId, product.getId())
                    .set(ProductSyncStateDO::getSyncStatus, ProductSyncTasks.SYNCED)
                    .set(ProductSyncStateDO::getUpdateTime, now));
          }
        });
  }

  private void refreshInTx(Long id, RemoteItem remote, List<DetailContent> detail) {
    ProductDO product = products.selectById(id);
    if (product == null || products.outsideRegistry(product.getId())) {
      throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
    }
    ProductSyncStateDO state = states.lockByProduct(id);
    // A task may have been created while this refresh was calling Weidian.
    taskBook.requireNoActiveTask(id);
    List<ProductSkuDO> skuRows = skuRows(id);
    boolean changed = ProductSyncSnapshots.differsFromSystem(product, skuRows, remote);
    var before = snapshot(product, skuRows, state == null ? null : state.getDetailSnapshot());
    write(product, remote, skuRows, current.id());
    boolean detailChanged =
        ProductSyncSnapshots.detailChanged(
            state == null ? null : state.getDetailSnapshot(), detail);
    saveRefreshedState(
        product,
        state,
        remote,
        detail,
        before,
        changed || detailChanged,
        detailChanged && !changed ? ProductSyncTasks.DETAIL_CHANGE : ProductSyncTasks.REFRESH);
  }

  /**
   * Applies a change read from Weidian (ADR-041 §5 steps 4-6). The caller already found the source
   * product and read Weidian outside this transaction; everything below runs under the sync-state
   * row lock. A product without unpushed changes takes the read values, a product with unpushed
   * changes gets a conflict task instead so an operator decides.
   */
  ApplyChangeResult applyRemoteChange(
      ProductDO product, RemoteItem remote, List<DetailContent> detail) {
    return tx.execute(
        status -> {
          ProductDO locked = products.selectById(product.getId());
          if (locked == null) {
            return new ApplyChangeResult(ApplyChangeOutcome.NO_CHANGE, null);
          }
          ProductSyncStateDO state = states.lockByProduct(product.getId());
          if (state == null || state.getRemoteSnapshot() == null) {
            return new ApplyChangeResult(ApplyChangeOutcome.NO_CHANGE, null);
          }
          // A task may have been created by another writer while this row was reading Weidian.
          if (taskBook.activeTaskId(product.getId()) != null) {
            return new ApplyChangeResult(ApplyChangeOutcome.DEFERRED, null);
          }
          // The baseline may have moved to this same read while we were outside the transaction.
          boolean itemChanged =
              !ProductSyncSnapshots.matchesBaselineIgnoringStock(state.getRemoteSnapshot(), remote);
          boolean detailChanged =
              ProductSyncSnapshots.detailChanged(state.getDetailSnapshot(), detail);
          if (!itemChanged && !detailChanged) {
            return new ApplyChangeResult(ApplyChangeOutcome.NO_CHANGE, null);
          }
          long revision = state.getRevision() == null ? 0L : state.getRevision();
          List<ProductSkuDO> rows = skuRows(locked.getId());
          if (state.getSourceSyncedRevision() == null
              || state.getSourceSyncedRevision() < revision) {
            // Trigger 2 of ADR-041 §6: Weidian changed while the system has unpushed edits.
            Long taskId =
                taskBook.createConflict(
                    locked, state, revision, ProductSyncSnapshots.of(remote, rows), CONFLICT_FOUND);
            return new ApplyChangeResult(ApplyChangeOutcome.UPDATED, taskId);
          }
          var before = snapshot(locked, rows, state.getDetailSnapshot());
          if (itemChanged) {
            write(locked, remote, rows, null);
          }
          Long taskId =
              saveRefreshedState(
                  locked,
                  state,
                  remote,
                  detail,
                  before,
                  true,
                  itemChanged ? ProductSyncTasks.WEIDIAN_CHANGE : ProductSyncTasks.DETAIL_CHANGE);
          return new ApplyChangeResult(ApplyChangeOutcome.UPDATED, taskId);
        });
  }

  /** What {@link #applyRemoteChange} did, so the push worker can record the inbox row. */
  record ApplyChangeResult(ApplyChangeOutcome outcome, Long taskId) {}

  /** No change or a deferral both leave the system untouched. */
  enum ApplyChangeOutcome {
    UPDATED,
    NO_CHANGE,
    DEFERRED
  }

  /**
   * Writes the read values that are present and replaces the SKU rows, then advances {@code
   * source_synced_revision} to the new revision and keeps the read values as the baseline. Copies
   * get a task only when a synchronised field changed (ADR-041 §7).
   */
  private Long saveRefreshedState(
      ProductDO product,
      ProductSyncStateDO state,
      RemoteItem remote,
      List<DetailContent> detail,
      Map<String, Object> before,
      boolean changed,
      String trigger) {
    Instant now = Instant.now();
    boolean created = state == null;
    if (created) {
      state = new ProductSyncStateDO();
      state.setTenantId(product.getTenantId());
      state.setProductId(product.getId());
      state.setCopySyncedRevision(0L);
      state.setCreateTime(now);
    }
    long revision = created ? 1 : state.getRevision() + 1;
    List<ProductSkuDO> existingSkus =
        skus.selectList(
            new LambdaQueryWrapper<ProductSkuDO>().eq(ProductSkuDO::getProductId, product.getId()));
    if (changed) {
      boolean fromPush =
          ProductSyncTasks.WEIDIAN_CHANGE.equals(trigger)
              || ProductSyncTasks.DETAIL_CHANGE.equals(trigger);
      var fields =
          new java.util.ArrayList<>(
              ProductSyncSnapshots.changedFields(
                  state.getRemoteSnapshot(), remote, fromPush, existingSkus));
      if (ProductSyncSnapshots.detailChanged(state.getDetailSnapshot(), detail)) {
        fields.add("detail");
      }
      if (remote.onSale() != null && fields.remove("status")) {
        fields.add(remote.onSale() ? "onSale" : "offSale");
      }
      if (fields.isEmpty()) {
        fields.add("product");
      }
      recordUpdate(product, revision, trigger, fields, now, before, detail);
    }
    int copies = kolItems.countCurrentByProduct(product.getId());
    state.setRevision(revision);
    state.setSourceSyncedRevision(revision);
    // Without copies there is nothing to push, so the copy revision advances even when a field
    // changed; with copies it stays behind until the copy task succeeds (ADR-041 §3).
    boolean settled = !changed || copies == 0;
    if (settled) {
      state.setCopySyncedRevision(revision);
    }
    state.setRemoteSnapshot(ProductSyncSnapshots.of(remote, existingSkus));
    if (detail != null) {
      state.setDetailSnapshot(ProductSyncSnapshots.detailSnapshot(detail));
    }
    boolean incomplete = ProductSyncSnapshots.incompleteModels(state.getRemoteSnapshot());
    state.setSyncStatus(
        incomplete
            ? ProductSyncTasks.FAILED
            : settled ? ProductSyncTasks.SYNCED : ProductSyncTasks.PENDING);
    state.setCopyFailed(0);
    state.setCopyTotal(copies);
    state.setLastError(
        incomplete ? ProductSyncSnapshots.incompleteReason(state.getRemoteSnapshot()) : null);
    if (settled && !incomplete) {
      state.setLastSyncedAt(now);
    }
    state.setUpdateTime(now);
    if (created) {
      states.insert(state);
    } else {
      states.updateById(state);
    }
    if (!changed || incomplete) {
      return null;
    }
    return taskBook.createForRevision(product, state, revision, trigger).orElse(null);
  }

  /**
   * Writes the read fields that are present. A field Weidian did not return is left unchanged
   * instead of failing (ADR-041 §9 row 3). A product with model rows keeps {@code stock} empty
   * because the stock lives on the model rows; a product without models takes the top-level stock.
   * {@code actor} is null for a system-side write.
   */
  private void write(
      ProductDO product, RemoteItem remote, List<ProductSkuDO> existing, Long actor) {
    Instant now = Instant.now();
    List<String> images = ProductSyncSnapshots.images(remote);
    List<RemoteSku> remoteSkus = remote.skus();
    BigDecimal price = ProductSyncSnapshots.effectivePrice(remote);
    // A SKU list Weidian did not return is not "no SKUs" for a product that already has model
    // rows: neither the stock nor the SKU rows are touched (ADR-041 §9 row 3). Without model rows
    // it is a model-less product and its top-level stock is kept.
    ProductSyncSnapshots.ModelState models = ProductSyncSnapshots.modelState(remote, existing);
    Integer stock = ProductSyncSnapshots.effectiveStock(remote, existing);
    Integer status = ProductSyncSnapshots.status(remote);
    boolean statusChanged = status != null && !status.equals(product.getStatus());

    boolean hasName = remote.name() != null && !remote.name().isBlank();
    boolean hasImages = !images.isEmpty();
    boolean hasStock = models == ProductSyncSnapshots.ModelState.MODELS || stock != null;
    String category = ProductRules.blankToNull(remote.categoryPath());
    if (hasName || hasImages || price != null || hasStock || status != null || category != null) {
      LambdaUpdateWrapper<ProductDO> update =
          new LambdaUpdateWrapper<ProductDO>().eq(ProductDO::getId, product.getId());
      if (category != null && category.length() <= ProductRules.MAX_CATEGORY) {
        update.set(ProductDO::getCategory, category);
      }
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
      if (models == ProductSyncSnapshots.ModelState.MODELS) {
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
    // An omitted skus field (incomplete or no models) leaves the model rows untouched; an explicit
    // empty list replaces them with none (ADR-041 §6).
    replaceSkus(product, remoteSkus, existing, now);
    if (statusChanged) {
      TransactionalEvents.publish(events, new ProductStatusChangedEvent(product.getId()));
    }
  }

  /**
   * Replaces the SKU rows of the product with the read ones, matched by {@code attr_key}. A SKU
   * whose price or stock was not read keeps its existing row; an incomplete read (a missing
   * attribute name or value, or a combination that cannot be keyed) deletes nothing.
   */
  private void replaceSkus(
      ProductDO product, List<RemoteSku> remoteSkus, List<ProductSkuDO> existing, Instant now) {
    if (remoteSkus == null) {
      return;
    }
    Map<String, ProductSkuDO> byKey = new HashMap<>();
    for (ProductSkuDO row : existing) {
      byKey.putIfAbsent(row.getAttrKey(), row);
    }
    Set<String> seen = new HashSet<>();
    boolean allStorable = true;
    int sort = 0;
    for (RemoteSku sku : remoteSkus) {
      if (!ProductSyncSnapshots.storable(sku)) {
        allStorable = false;
        continue;
      }
      String key = ProductSkuKey.of(sku.attributes());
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
        row.setAttrValues(attrValues);
        row.setPrice(sku.price());
        row.setStock(sku.stock());
        if (sku.merchantCode() != null) {
          row.setMerchantCode(sku.merchantCode());
        }
        if (sku.imageUrl() != null) {
          row.setImageUrl(sku.imageUrl());
        }
        row.setSort(sort);
        row.setUpdateTime(now);
        skus.insert(row);
      } else {
        row.setAttrValues(attrValues);
        row.setPrice(sku.price());
        row.setStock(sku.stock());
        if (sku.merchantCode() != null) {
          row.setMerchantCode(sku.merchantCode());
        }
        if (sku.imageUrl() != null) {
          row.setImageUrl(sku.imageUrl());
        }
        row.setSort(sort);
        row.setUpdateTime(now);
        skus.updateById(row);
      }
      sort++;
    }
    if (!allStorable) {
      return;
    }
    for (ProductSkuDO row : existing) {
      if (!seen.contains(row.getAttrKey())) {
        skus.deleteById(row.getId());
      }
    }
  }

  private void writeEdit(
      ProductDO product, List<ProductSkuDO> skuRows, EditProductCommand c, Instant now) {
    List<String> images = c.images();
    boolean hasSkus = !skuRows.isEmpty();
    LambdaUpdateWrapper<ProductDO> update =
        new LambdaUpdateWrapper<ProductDO>()
            .eq(ProductDO::getId, product.getId())
            .set(ProductDO::getName, c.name().strip())
            .set(ProductDO::getCategory, ProductRules.blankToNull(c.category()))
            .set(ProductDO::getRate, c.rate())
            .set(
                ProductDO::getImages,
                JSON.writeValueAsString(images),
                "typeHandler=" + JsonbStringTypeHandler.class.getName())
            .set(ProductDO::getImageUrl, images.getFirst())
            // The item-level price follows the models, the same rule as a refresh (ADR-041 §4).
            .set(ProductDO::getPrice, hasSkus ? lowestSkuPrice(c.skus()) : c.price())
            .set(ProductDO::getUpdateBy, current.id())
            .set(ProductDO::getUpdateTime, now);
    if (!hasSkus) {
      update.set(ProductDO::getStock, c.stock());
    }
    products.update(null, update);
    if (hasSkus) {
      writeSkuEdit(product, skuRows, c.skus(), now);
    }
  }

  /**
   * Applies the complete target set: existing rows take the submitted price and stock, omitted rows
   * are logically deleted, and new rows are inserted at the end of {@code sort}.
   */
  private void writeSkuEdit(
      ProductDO product,
      List<ProductSkuDO> skuRows,
      List<EditProductCommand.EditSku> edits,
      Instant now) {
    Map<Long, EditProductCommand.EditSku> byId = new HashMap<>();
    for (EditProductCommand.EditSku edit : edits) {
      if (edit != null && edit.id() != null) {
        byId.put(edit.id(), edit);
      }
    }
    int nextSort =
        skuRows.stream()
            .map(ProductSkuDO::getSort)
            .filter(Objects::nonNull)
            .max(Integer::compare)
            .map(value -> value + 1)
            .orElse(0);
    for (ProductSkuDO row : skuRows) {
      EditProductCommand.EditSku edit = byId.get(row.getId());
      if (edit == null) {
        skus.deleteById(row.getId());
        continue;
      }
      row.setPrice(edit.price());
      row.setStock(edit.stock());
      if (edit.merchantCode() != null) {
        row.setMerchantCode(edit.merchantCode());
      }
      row.setUpdateTime(now);
      skus.updateById(row);
    }
    for (EditProductCommand.EditSku edit : edits) {
      if (edit == null || edit.id() != null) {
        continue;
      }
      List<ItemAttribute> attributes = normalizeAttributes(edit.attrValues());
      ProductSkuDO row = new ProductSkuDO();
      row.setTenantId(product.getTenantId());
      row.setProductId(product.getId());
      row.setAttrKey(ProductSkuKey.of(attributes));
      row.setAttrValues(ProductSkuKey.attrValuesJson(attributes));
      row.setPrice(edit.price());
      row.setStock(edit.stock());
      if (edit.merchantCode() != null) {
        row.setMerchantCode(edit.merchantCode());
      }
      row.setSort(nextSort++);
      row.setCreateTime(now);
      row.setUpdateTime(now);
      skus.insert(row);
    }
  }

  private static List<ItemAttribute> normalizeAttributes(
      List<EditProductCommand.EditAttribute> values) {
    List<ItemAttribute> attributes = new ArrayList<>();
    for (EditProductCommand.EditAttribute value : values) {
      attributes.add(new ItemAttribute(value.attrTitle().strip(), value.attrValue().strip()));
    }
    return attributes;
  }

  private static BigDecimal lowestSkuPrice(List<EditProductCommand.EditSku> edits) {
    return edits.stream()
        .map(EditProductCommand.EditSku::price)
        .min(Comparator.naturalOrder())
        .orElseThrow();
  }

  private void validateEdit(ProductDO product, List<ProductSkuDO> skuRows, EditProductCommand c) {
    if (c.images() == null || c.images().isEmpty()) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, "至少需要一张图片", null);
    }
    if (c.expectedRevision() == null) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, "缺少修订号", null);
    }
    if (!skuRows.isEmpty()) {
      if (c.stock() != null) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, STOCK_UNSUPPORTED, null);
      }
      validateSkuEdit(skuRows, c.skus());
      return;
    }
    if (c.skus() != null) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKUS_NOT_ALLOWED, null);
    }
    if (c.stock() == null) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, STOCK_REQUIRED, null);
    }
  }

  /**
   * Validates the complete target model set (task 180): existing ids update, {@code attrValues}
   * adds, omitted ids delete, and the result must stay a non-empty set of at most 500 models.
   */
  private void validateSkuEdit(List<ProductSkuDO> skuRows, List<EditProductCommand.EditSku> edits) {
    if (edits == null || edits.isEmpty()) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKUS_REQUIRED, null);
    }
    Map<Long, ProductSkuDO> current = new HashMap<>();
    Set<String> existingKeys = new HashSet<>();
    for (ProductSkuDO row : skuRows) {
      current.put(row.getId(), row);
      if (row.getAttrKey() != null) {
        existingKeys.add(row.getAttrKey());
      }
    }
    int expectedAttributes =
        skuRows.isEmpty() ? 0 : ProductSkuKey.attributes(skuRows.getFirst().getAttrValues()).size();
    Set<Long> kept = new HashSet<>();
    Set<String> newKeys = new HashSet<>();
    Set<String> newAttributeNames = null;
    int added = 0;
    for (EditProductCommand.EditSku edit : edits) {
      if (edit == null || (edit.id() == null) == (edit.attrValues() == null)) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_SHAPE_INVALID, null);
      }
      if (edit.price() == null || edit.price().signum() < 0) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_PRICE_INVALID, null);
      }
      if (edit.stock() == null || edit.stock() < 0) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_STOCK_INVALID, null);
      }
      if (edit.id() != null) {
        if (!current.containsKey(edit.id())) {
          throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_UNKNOWN, null);
        }
        if (!kept.add(edit.id())) {
          throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_DUPLICATE, null);
        }
        continue;
      }
      if (edit.attrValues().isEmpty()) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_ATTR_REQUIRED, null);
      }
      if (edit.attrValues().size() != expectedAttributes) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_ATTR_COUNT, null);
      }
      Set<String> names = new HashSet<>();
      for (EditProductCommand.EditAttribute attribute : edit.attrValues()) {
        if (attribute == null
            || attribute.attrTitle() == null
            || attribute.attrTitle().isBlank()
            || attribute.attrValue() == null
            || attribute.attrValue().isBlank()) {
          throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_ATTR_MISSING, null);
        }
        String title = attribute.attrTitle().strip();
        if (!names.add(title)) {
          throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_ATTR_DUPLICATE, null);
        }
        if (attribute.attrValue().strip().isEmpty()) {
          throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_ATTR_MISSING, null);
        }
      }
      if (newAttributeNames == null) {
        newAttributeNames = names;
      } else if (!newAttributeNames.equals(names)) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_ATTR_NAMES, null);
      }
      List<ItemAttribute> attributes = normalizeAttributes(edit.attrValues());
      String key = ProductSkuKey.of(attributes);
      if (key.length() > ProductSkuKey.MAX_LENGTH) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_KEY_TOO_LONG, null);
      }
      if (existingKeys.contains(key) || !newKeys.add(key)) {
        throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_DUPLICATE, null);
      }
      added++;
    }
    int total = kept.size() + added;
    if (total == 0) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKUS_REQUIRED, null);
    }
    if (total > MAX_SKUS) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED, SKU_TOO_MANY, null);
    }
  }

  /**
   * True when the edit changes a synchronised field (name, image list, price, stock or a model's
   * price/stock). Category and rate are system-only fields and never create a task (ADR-041 §1).
   */
  private List<String> editedFields(
      ProductDO product, List<ProductSkuDO> skuRows, EditProductCommand c) {
    var fields = new java.util.ArrayList<String>();
    if (!c.name().strip().equals(product.getName())) {
      fields.add("name");
    }
    if (!c.images().equals(ProductSyncSnapshots.images(product))) {
      fields.add("images");
    }
    boolean priceChanged = false;
    boolean stockChanged = false;
    if (skuRows.isEmpty()) {
      priceChanged =
          c.price() != null
              && (product.getPrice() == null || c.price().compareTo(product.getPrice()) != 0);
      stockChanged = !Objects.equals(c.stock(), product.getStock());
    } else {
      Map<Long, EditProductCommand.EditSku> edits = new HashMap<>();
      Set<Long> submittedExisting = new HashSet<>();
      boolean added = false;
      for (EditProductCommand.EditSku edit : c.skus()) {
        if (edit == null) {
          continue;
        }
        if (edit.id() == null) {
          added = true;
        } else {
          edits.put(edit.id(), edit);
          submittedExisting.add(edit.id());
        }
      }
      boolean structureChanged = added || submittedExisting.size() != skuRows.size();
      for (ProductSkuDO row : skuRows) {
        if (!submittedExisting.contains(row.getId())) {
          structureChanged = true;
        }
        EditProductCommand.EditSku edit = edits.get(row.getId());
        if (edit == null) {
          continue;
        }
        priceChanged |= edit.price().compareTo(row.getPrice()) != 0;
        structureChanged |=
            edit.merchantCode() != null
                && !Objects.equals(
                    edit.merchantCode(), Objects.toString(row.getMerchantCode(), ""));
        stockChanged |= !Objects.equals(edit.stock(), row.getStock());
      }
      if (structureChanged) {
        fields.add("skus");
      }
    }
    if (priceChanged) {
      fields.add("price");
    }
    if (stockChanged) {
      fields.add("stock");
    }
    return fields;
  }

  // Capture SKU values before writeSkuEdit mutates its input rows.
  private static Map<String, Object> snapshot(
      ProductDO product, List<ProductSkuDO> rows, String detail) {
    Map<String, Object> values = new HashMap<>();
    values.put("name", product.getName());
    values.put("price", product.getPrice());
    values.put("stock", product.getStock());
    values.put("status", product.getStatus());
    values.put("images", ProductSyncSnapshots.images(product));
    values.put("detail", ProductSyncSnapshots.detail(detail));
    values.put(
        "skus",
        rows.stream()
            .map(
                row ->
                    new SkuValue(
                        row.getAttrKey(),
                        row.getAttrValues() == null ? null : JSON.readTree(row.getAttrValues()),
                        row.getPrice(),
                        row.getStock(),
                        row.getImageUrl(),
                        row.getMerchantCode()))
            .toList());
    return values;
  }

  private record SkuValue(
      String key,
      Object attributes,
      BigDecimal price,
      Integer stock,
      String image,
      String merchantCode) {}

  private void recordUpdate(
      ProductDO product,
      long revision,
      String origin,
      List<String> fields,
      Instant time,
      Map<String, Object> before,
      List<DetailContent> detail) {
    var after = snapshot(require(product.getId()), skuRows(product.getId()), null);
    after.put("detail", detail);
    var keys = new java.util.HashSet<>(fields);
    if (keys.contains("offSale") || keys.contains("onSale")) {
      keys.add("status");
    }
    if (keys.contains("price") || keys.contains("stock")) {
      keys.add("skus");
    }
    if (!keys.contains("product")) {
      before.keySet().retainAll(keys);
      after.keySet().retainAll(keys);
    }
    tasks.recordUpdate(
        product.getTenantId(),
        product.getId(),
        revision,
        origin,
        String.join(",", fields),
        time,
        JSON.writeValueAsString(Map.of("before", before, "after", after)));
  }

  private ProductDO require(Long id) {
    ProductDO product = products.selectById(id);
    if (product == null || products.outsideRegistry(product.getId())) {
      throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
    }
    return product;
  }

  private void requireBaselineRow(ProductSyncStateDO state) {
    if (state == null || state.getRemoteSnapshot() == null) {
      throw new BusinessException(ErrorCode.PRODUCT_REMOTE_NOT_LOADED);
    }
  }

  private void requireBaseline(ProductSyncStateDO state) {
    requireBaselineRow(state);
    if (ProductSyncSnapshots.incompleteModels(state.getRemoteSnapshot())) {
      throw new BusinessException(
          ErrorCode.PRODUCT_REMOTE_NOT_LOADED,
          ProductSyncSnapshots.incompleteReason(state.getRemoteSnapshot()),
          null);
    }
  }

  private ShopDO requireShop(ProductDO product) {
    ShopDO shop = shops.requireEnabled(product.getShopId());
    if (!copies.isShopAuthorized(product.getShopId())) {
      throw new BusinessException(ErrorCode.WEIDIAN_SHOP_NOT_AUTHORIZED);
    }
    return shop;
  }

  private List<DetailContent> readDetail(RemoteItem remote) {
    try {
      return weidian.readDetail(remote).orElse(null);
    } catch (BusinessException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED, WEIDIAN_FAILED, null);
    }
  }

  private RemoteItem read(ProductDO product, String knownAttrListJson) {
    RemoteItem remote;
    try {
      var probed =
          knownAttrListJson == null
              ? weidian.probe(product.getShopId(), product.getWeidianItemId())
              : weidian.probe(product.getShopId(), product.getWeidianItemId(), knownAttrListJson);
      remote =
          probed
              // Weidian answers item.get for other sellers' items too (task 137); such a snapshot
              // must not be written into this company's product.
              .filter(RemoteItem::sellerConfirmed)
              .orElseThrow(
                  () ->
                      new BusinessException(
                          ErrorCode.PRODUCT_REMOTE_NOT_FOUND, WEIDIAN_MISSING, null));
    } catch (BusinessException e) {
      throw e;
    } catch (RuntimeException e) {
      // The port rethrows Weidian API and transport failures unchanged; both are 502 here.
      throw new BusinessException(ErrorCode.WEIDIAN_API_FAILED, WEIDIAN_FAILED, null);
    }
    return remote;
  }

  private List<ProductSkuDO> skuRows(Long productId) {
    return skus.selectList(
        new LambdaQueryWrapper<ProductSkuDO>()
            .eq(ProductSkuDO::getProductId, productId)
            .orderByAsc(ProductSkuDO::getSort, ProductSkuDO::getId));
  }
}
