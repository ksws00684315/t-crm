package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.tcrm.admin.product.api.WeidianItemCopyApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.DetailContent;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemValues;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteItem;
import com.tcrm.admin.product.api.WeidianItemSyncApi.RemoteSku;
import com.tcrm.admin.product.api.WeidianItemSyncApi.SkuAddition;
import com.tcrm.admin.product.api.WeidianItemSyncApi.SkuValue;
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
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.system.api.EnabledTenantApi;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Background worker of the source-product sync (ADR-041 §4 step 3, §9). One bounded pool, a detail
 * claimed by a conditional {@code update_time} bump that doubles as the claim lease (the same rule
 * as {@link KolCleanupWorker}), retryable Weidian failures backing off as in {@code
 * LinkIndexSyncJob}, and a two-second idle poll. The source detail goes first; the copies run only
 * after it succeeded. Every Weidian call happens outside the transaction, and the company of the
 * detail is switched in before any system write (disabled companies are skipped).
 */
@Component
public class ProductSyncWorker implements ApplicationRunner {
  private static final Logger LOG = LoggerFactory.getLogger(ProductSyncWorker.class);

  static final int POLL = 20;
  static final int RESUME = 500;
  private static final int ERROR_MAX = 500;

  static final String SHOP_DISABLED = "源商品所在店铺已停用";
  static final String SHOP_UNAUTHORIZED = "源商品所在店铺未完成微店授权";
  static final String COPY_SHOP_DISABLED = "副本所在店铺已停用";
  static final String COPY_SHOP_UNAUTHORIZED = "副本所在店铺未完成微店授权";
  static final String ITEM_MISSING = "微店中找不到该商品";
  static final String IMAGE_MISSING = "商品没有图片，无法同步到微店";
  static final String PRODUCT_MISSING = "源商品不存在";
  static final String COPY_GONE = "副本已失效，不再同步";
  static final String SOURCE_FAILED = "源商品同步失败，未处理";
  static final String UNKNOWN_FAILURE = "同步失败，请稍后重试";
  static final String SKU_STRUCTURE_UNSUPPORTED = "型号结构不一致，需要人工处理";
  static final String ATTRIBUTE_READ_ANOMALY = WeidianItemSyncApi.ATTRIBUTE_READ_ANOMALY;
  private static final String UNMATCHED_MODEL = "无法对应的型号";
  private static final Duration REREAD_DELAY = Duration.ofSeconds(2);
  static final int REREAD_ATTEMPTS = 5;

  /** Upper bound of the per-item attrList cache used by copies; oldest entries are evicted. */
  static final int KNOWN_ATTR_LIST_LIMIT = 512;

  private final ProductSyncTaskMapper tasks;
  private final ProductSyncTaskItemMapper items;
  private final ProductSyncStateMapper states;
  private final ProductMapper products;
  private final ProductSkuMapper skus;
  private final KolItemMapper kolItems;
  private final ProductSyncTasks book;
  private final ShopService shops;
  private final WeidianItemCopyApi copies;
  private final WeidianItemSyncApi weidian;
  private final EnabledTenantApi tenants;
  private final TransactionTemplate tx;
  private final Duration claimLease;
  private final Duration rereadDelay;
  private final ExecutorService executor;
  private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();

  /** Last attrList seen per target item; the source product also stores it in its baseline. */
  private final BoundedAttrListCache knownAttrLists;

  /** Background execution switch, initialized from {@code crm.product-sync.enabled}. */
  private final AtomicBoolean scheduled;

  @Autowired
  public ProductSyncWorker(
      ProductSyncTaskMapper tasks,
      ProductSyncTaskItemMapper items,
      ProductSyncStateMapper states,
      ProductMapper products,
      ProductSkuMapper skus,
      KolItemMapper kolItems,
      ProductSyncTasks book,
      ShopService shops,
      WeidianItemCopyApi copies,
      WeidianItemSyncApi weidian,
      EnabledTenantApi tenants,
      TransactionTemplate tx,
      @Value("${crm.product-sync.enabled:false}") boolean enabled,
      @Value("${crm.product-sync.worker-threads:2}") int threads,
      @Value("${crm.product-sync.worker-queue:200}") int queue,
      @Value("${crm.product-sync.claim-lease-seconds:300}") int claimLeaseSeconds) {
    this(
        tasks,
        items,
        states,
        products,
        skus,
        kolItems,
        book,
        shops,
        copies,
        weidian,
        tenants,
        tx,
        Duration.ofSeconds(Math.max(30, claimLeaseSeconds)),
        new ThreadPoolExecutor(
            Math.max(1, threads),
            Math.max(1, threads),
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(Math.max(1, queue)),
            namedThreads(),
            new ThreadPoolExecutor.CallerRunsPolicy()),
        enabled,
        KNOWN_ATTR_LIST_LIMIT,
        REREAD_DELAY);
  }

  /** Test constructor with an explicit reread delay. */
  ProductSyncWorker(
      ProductSyncTaskMapper tasks,
      ProductSyncTaskItemMapper items,
      ProductSyncStateMapper states,
      ProductMapper products,
      ProductSkuMapper skus,
      KolItemMapper kolItems,
      ProductSyncTasks book,
      ShopService shops,
      WeidianItemCopyApi copies,
      WeidianItemSyncApi weidian,
      EnabledTenantApi tenants,
      TransactionTemplate tx,
      Duration claimLease,
      ExecutorService executor,
      boolean enabled,
      Duration rereadDelay) {
    this(
        tasks,
        items,
        states,
        products,
        skus,
        kolItems,
        book,
        shops,
        copies,
        weidian,
        tenants,
        tx,
        claimLease,
        executor,
        enabled,
        KNOWN_ATTR_LIST_LIMIT,
        rereadDelay);
  }

  /** Test constructor with an explicit attrList cache bound. */
  ProductSyncWorker(
      ProductSyncTaskMapper tasks,
      ProductSyncTaskItemMapper items,
      ProductSyncStateMapper states,
      ProductMapper products,
      ProductSkuMapper skus,
      KolItemMapper kolItems,
      ProductSyncTasks book,
      ShopService shops,
      WeidianItemCopyApi copies,
      WeidianItemSyncApi weidian,
      EnabledTenantApi tenants,
      TransactionTemplate tx,
      Duration claimLease,
      ExecutorService executor,
      boolean enabled,
      int knownAttrListLimit) {
    this(
        tasks,
        items,
        states,
        products,
        skus,
        kolItems,
        book,
        shops,
        copies,
        weidian,
        tenants,
        tx,
        claimLease,
        executor,
        enabled,
        knownAttrListLimit,
        REREAD_DELAY);
  }

  /** Full constructor. */
  ProductSyncWorker(
      ProductSyncTaskMapper tasks,
      ProductSyncTaskItemMapper items,
      ProductSyncStateMapper states,
      ProductMapper products,
      ProductSkuMapper skus,
      KolItemMapper kolItems,
      ProductSyncTasks book,
      ShopService shops,
      WeidianItemCopyApi copies,
      WeidianItemSyncApi weidian,
      EnabledTenantApi tenants,
      TransactionTemplate tx,
      Duration claimLease,
      ExecutorService executor,
      boolean enabled,
      int knownAttrListLimit,
      Duration rereadDelay) {
    this.tasks = tasks;
    this.items = items;
    this.states = states;
    this.products = products;
    this.skus = skus;
    this.kolItems = kolItems;
    this.book = book;
    this.shops = shops;
    this.copies = copies;
    this.weidian = weidian;
    this.tenants = tenants;
    this.tx = tx;
    this.claimLease = claimLease;
    this.rereadDelay = rereadDelay;
    this.executor = executor;
    this.knownAttrLists = new BoundedAttrListCache(knownAttrListLimit);
    this.scheduled = new AtomicBoolean(enabled);
  }

  /**
   * False stops background execution: no two-second poll and no startup resume; tests drive {@link
   * #processTask} themselves.
   */
  public void setScheduled(boolean enabled) {
    scheduled.set(enabled);
  }

  /** Two-second idle poll over unfinished tasks with a due detail. */
  @Scheduled(fixedDelay = 2_000)
  public void scheduled() {
    if (!scheduled.get()) {
      return;
    }
    List<Long> due =
        TenantScope.callSystem(
            "find due product sync tasks", () -> tasks.listDueIds(Instant.now(), POLL));
    Set<Long> enabled = enabledTenants();
    for (Long taskId : due) {
      submit(taskId, enabled);
    }
  }

  /** Unfinished tasks resumed after a restart, oldest first. */
  @Override
  public void run(ApplicationArguments args) {
    if (!scheduled.get()) {
      return;
    }
    List<Long> unfinished =
        TenantScope.callSystem(
            "resume unfinished product sync tasks", () -> tasks.listUnfinishedIds(RESUME));
    Set<Long> enabled = enabledTenants();
    for (Long taskId : unfinished) {
      LOG.info("Resuming product sync task {}", taskId);
      submit(taskId, enabled);
    }
  }

  @PreDestroy
  public void shutdown() {
    executor.shutdownNow();
  }

  void submit(long taskId, Set<Long> enabled) {
    if (!inFlight.add(taskId)) {
      return;
    }
    try {
      executor.execute(
          com.tcrm.admin.shared.TraceTask.capture(
              () -> {
                try {
                  processTask(taskId, enabled);
                } finally {
                  inFlight.remove(taskId);
                }
              }));
    } catch (RejectedExecutionException e) {
      inFlight.remove(taskId);
    }
  }

  /** Processes one task synchronously in the calling thread; used by the integration tests. */
  public void processTask(long taskId) {
    processTask(taskId, enabledTenants());
  }

  /**
   * Loads the task without a company filter, skips disabled companies and processes the rest in the
   * task's company (ADR-041 §9: the worker runs per company).
   */
  void processTask(long taskId, Set<Long> enabled) {
    ProductSyncTaskDO task =
        TenantScope.callSystem("load product sync task for worker", () -> tasks.selectById(taskId));
    if (task == null || !unfinished(task.getStatus())) {
      return;
    }
    if (!enabled.contains(task.getTenantId())) {
      return;
    }
    TenantScope.runCompany(task.getTenantId(), () -> processInCompany(task));
  }

  private void processInCompany(ProductSyncTaskDO task) {
    Instant now = Instant.now();
    if (!claimTask(task, now)) {
      return;
    }
    List<ProductSyncTaskItemDO> details = items.listByTask(task.getId());
    ProductDO product = products.selectById(task.getProductId());
    if (product == null || products.outsideRegistry(product.getId())) {
      failWholeTask(task, details, PRODUCT_MISSING);
      return;
    }
    ProductSyncStateDO state = state(product.getId());
    if (state == null) {
      failWholeTask(task, details, "商品缺少同步状态");
      return;
    }

    ProductSyncTaskItemDO source =
        details.stream()
            .filter(row -> ProductSyncTasks.SOURCE.equals(row.getTargetType()))
            .findFirst()
            .orElse(null);
    if (source != null && !ProductSyncTasks.terminal(source.getStatus())) {
      Outcome outcome = processSource(task, product, state, source);
      if (outcome == Outcome.RETRY || outcome == Outcome.STOP) {
        return;
      }
      if (outcome == Outcome.FAILED) {
        skipRemainingCopies(task, "源商品同步失败，未处理");
        finish(task, product);
        return;
      }
      state = state(product.getId());
      product = products.selectById(product.getId());
    }
    for (ProductSyncTaskItemDO copy : details) {
      if (!ProductSyncTasks.COPY.equals(copy.getTargetType())
          || ProductSyncTasks.terminal(copy.getStatus())) {
        continue;
      }
      Outcome outcome = processCopy(task, product, copy, source == null);
      if (outcome == Outcome.RETRY || outcome == Outcome.STOP) {
        return;
      }
    }
    finish(task, product);
  }

  private Outcome processSource(
      ProductSyncTaskDO task,
      ProductDO product,
      ProductSyncStateDO state,
      ProductSyncTaskItemDO source) {
    // The revision read when this round started is what the push is based on; an edit made during
    // the push must stay behind so the task continues and pushes it (ADR-041 §3).
    long pushedRevision = state.getRevision();
    if (!claimItem(source)) {
      return Outcome.STOP;
    }
    try {
      requireShop(product.getShopId(), SHOP_DISABLED, SHOP_UNAUTHORIZED);
      RemoteItem remote =
          read(
              source.getShopId(),
              source.getWeidianItemId(),
              ProductSyncSnapshots.knownAttrList(state.getRemoteSnapshot()));
      // Conflict detection compares the read values with the baseline before any write (ADR-041
      // §6).
      if (!ProductSyncSnapshots.matchesBaseline(state.getRemoteSnapshot(), remote)) {
        conflict(task, product, state, source, remote);
        return Outcome.STOP;
      }
      if (statusOnlyTask(task, state, true)) {
        // A status-only change uses weidian.item.onSale and never sends the full item, so a
        // baseline with unreadable models can still be put on or off sale (issue #370).
        String baseline = pushSourceStatus(product, source, state.getRemoteSnapshot(), remote);
        recordSuccess(source, pushedRevision, baseline, null);
        return Outcome.OK;
      }
      List<ProductSkuDO> rows = skuRows(product.getId());
      SourcePush pushed = pushSource(product, remote, rows);
      // A successful source push re-reads the item and refreshes the baseline (ADR-041 §4 step 6).
      String baseline = rereadSourceBaseline(product, source, rows, pushed, remote.attrListJson());
      recordSuccess(source, pushedRevision, baseline, pushed.remark());
      return Outcome.OK;
    } catch (RuntimeException e) {
      return failure(source, e, true);
    }
  }

  private Outcome processCopy(
      ProductSyncTaskDO task, ProductDO product, ProductSyncTaskItemDO copy, boolean copyOnlyTask) {
    if (!claimItem(copy)) {
      // Backing off or owned by another worker: let the other due copies of this round proceed.
      return Outcome.OK;
    }
    try {
      KolItemDO mapping = kolItems.selectById(copy.getKolItemId());
      if (mapping == null
          || mapping.getValidTo() != null
          || !Objects.equals(mapping.getShopId(), copy.getShopId())
          || !Objects.equals(mapping.getWeidianItemId(), copy.getWeidianItemId())
          || !Objects.equals(mapping.getKolId(), copy.getKolId())
          || (kolItems.registryEnabled() && !kolItems.verified(product.getId(), mapping.getId()))) {
        skip(copy, COPY_GONE);
        touchTask(task.getId(), Instant.now());
        return Outcome.OK;
      }
      requireShop(copy.getShopId(), COPY_SHOP_DISABLED, COPY_SHOP_UNAUTHORIZED);
      RemoteItem remote = read(copy.getShopId(), copy.getWeidianItemId(), null);
      // Read the revision right before the push, so an edit made while pushing stays behind.
      ProductSyncStateDO before = state(product.getId());
      Long pushedRevision = before == null ? null : before.getRevision();
      List<DetailContent> detail =
          before == null ? null : ProductSyncSnapshots.detail(before.getDetailSnapshot());
      boolean statusOnly = statusOnlyTask(task, before, false);
      boolean detailOnly =
          !statusOnly
              && copyOnlyTask
              && ProductSyncTasks.DETAIL_CHANGE.equals(task.getTriggerType())
              && Objects.equals(task.getBasedOnRevision(), pushedRevision);
      String remark;
      if (statusOnly) {
        pushCopyStatus(product, copy, remote);
        remark = null;
      } else if (detailOnly) {
        pushDetailOnly(remote, detail);
        remark = null;
      } else {
        remark = pushCopy(product, remote, detail);
        confirmCopyStatus(product, copy, remote);
      }
      recordSuccess(copy, pushedRevision, null, remark);
      return Outcome.OK;
    } catch (RuntimeException e) {
      return failure(copy, e, false);
    }
  }

  /**
   * Pushes the source item (ADR-041 §4 step 4) and reconciles its model structure like a copy:
   * matched models take the system price and stock, models only the system has are added, and
   * models only the item has are deleted. Only a product without models gets the extra item-level
   * stock call.
   */
  private SourcePush pushSource(ProductDO product, RemoteItem remote, List<ProductSkuDO> rows) {
    ProductSyncSnapshots.ModelState models = ProductSyncSnapshots.modelState(remote, rows);
    if (models == ProductSyncSnapshots.ModelState.MODELS
        && !ProductSyncSnapshots.complete(remote.skus())) {
      throw new IllegalStateException(ATTRIBUTE_READ_ANOMALY);
    }
    if (models == ProductSyncSnapshots.ModelState.MODELS && rows.isEmpty()) {
      throw new IllegalStateException("本地缺少型号映射，请从微店更新商品并核对型号后再同步");
    }
    SkuPlan plan = skuPlan(rows, remote.skus(), true);
    weidian.update(remote, values(product, rows, plan.values()));
    for (SkuAddition addition : plan.additions()) {
      changeSku(() -> weidian.addSku(remote, addition));
    }
    for (Long skuId : plan.deletions()) {
      changeSku(() -> weidian.deleteSku(remote.shopId(), remote.itemId(), skuId));
    }
    boolean stockPushed = false;
    if (ProductSyncSnapshots.pushesItemStock(remote, rows) && product.getStock() != null) {
      weidian.updateStock(remote.shopId(), remote.itemId(), product.getStock());
      stockPushed = true;
    }
    return new SourcePush(plan.remark(), plan, stockPushed);
  }

  /**
   * True when every revision this target has not synced yet changed only the sale status. The
   * change is then pushed through {@code weidian.item.onSale}; the existing {@code SYSTEM_EDIT}
   * trigger and task table stay unchanged, and the update log is the marker (issue #370).
   */
  private boolean statusOnlyTask(ProductSyncTaskDO task, ProductSyncStateDO state, boolean source) {
    if (state == null || task.getBasedOnRevision() == null) {
      return false;
    }
    Long synced = source ? state.getSourceSyncedRevision() : state.getCopySyncedRevision();
    long after = synced == null ? 0L : synced;
    long through = task.getBasedOnRevision();
    if (through <= after) {
      return false;
    }
    List<String> changed = tasks.changedFieldsBetween(task.getProductId(), after, through);
    if (changed == null || changed.isEmpty()) {
      return false;
    }
    return changed.stream().allMatch(field -> "onSale".equals(field) || "offSale".equals(field));
  }

  /**
   * Pushes the system sale status of the source item alone and updates only the baseline status.
   */
  private String pushSourceStatus(
      ProductDO product, ProductSyncTaskItemDO source, String baseline, RemoteItem remote) {
    boolean onSale = product.getStatus() != null && product.getStatus() == 1;
    weidian.updateOnSale(remote, onSale);
    confirmStatus(
        product,
        source.getShopId(),
        source.getWeidianItemId(),
        remote,
        "微店回读未确认商品上下架状态，请核对后重试，商品 ID " + product.getWeidianItemId());
    return ProductSyncSnapshots.withStatus(baseline, onSale ? 1 : 0);
  }

  /** Pushes the system sale status of one copy alone; no other field is echoed. */
  private void pushCopyStatus(ProductDO product, ProductSyncTaskItemDO copy, RemoteItem remote) {
    boolean onSale = product.getStatus() != null && product.getStatus() == 1;
    weidian.updateOnSale(remote, onSale);
    confirmStatus(
        product, copy.getShopId(), copy.getWeidianItemId(), remote, "微店回读未确认子商品上下架状态，请核对后重试");
  }

  /**
   * Re-reads the item after a push and refreshes the baseline (ADR-041 §4 step 6). Weidian's writes
   * are eventually consistent, so the first read right after the write can still return the old
   * values; poll briefly until the read confirms the values this push wrote. Carries the attrList
   * from the pre-push read so a Weidian response that omits attrList after {@code sku.delete} still
   * resolves model attributes; if the attributes cannot be read at all, fail after one retry as
   * before (task 180). A read that never confirms the pushed values fails the detail without
   * overwriting the baseline, so the old values are not stored as a baseline and mistaken for a
   * Weidian change on the next round.
   */
  private String rereadSourceBaseline(
      ProductDO product,
      ProductSyncTaskItemDO source,
      List<ProductSkuDO> rows,
      SourcePush pushed,
      String knownAttrListJson) {
    String mismatch = null;
    for (int attempt = 0; attempt < REREAD_ATTEMPTS; attempt++) {
      RemoteItem after = read(source.getShopId(), source.getWeidianItemId(), knownAttrListJson);
      if (!attributesReadable(after, rows)) {
        if (attempt == 0) {
          pauseBeforeReread();
          continue;
        }
        if (mismatch == null) {
          throw new IllegalStateException(ATTRIBUTE_READ_ANOMALY);
        }
      } else {
        mismatch = sourceMismatch(product, after, rows, pushed);
        if (mismatch == null) {
          return ProductSyncSnapshots.of(after, rows);
        }
      }
      if (attempt + 1 < REREAD_ATTEMPTS) {
        pauseBeforeReread();
      }
    }
    throw new IllegalStateException(mismatch == null ? ATTRIBUTE_READ_ANOMALY : mismatch);
  }

  static void verifySource(ProductDO product, RemoteItem after) {
    String mismatch = sourceMismatch(product, after, List.of(), null);
    if (mismatch != null) {
      throw new IllegalStateException(mismatch);
    }
  }

  /** Null when the read reflects this push, otherwise the operator-facing reason it does not. */
  private static String sourceMismatch(
      ProductDO product, RemoteItem after, List<ProductSkuDO> rows, SourcePush pushed) {
    if (product.getStatus() != null
        && !Objects.equals(product.getStatus(), ProductSyncSnapshots.status(after))) {
      return "微店回读未确认商品上下架状态，请核对后重试，商品 ID " + product.getWeidianItemId();
    }
    if (!Objects.equals(
        ProductRules.blankToNull(product.getName()), ProductRules.blankToNull(after.name()))) {
      return "微店回读未确认商品标题，请核对后重试，商品 ID " + product.getWeidianItemId();
    }
    BigDecimal expectedPrice = rows.isEmpty() ? product.getPrice() : lowestSkuPrice(rows);
    BigDecimal readPrice = ProductSyncSnapshots.effectivePrice(after);
    // A pushed field that comes back missing is not confirmation: retry and then fail without
    // overwriting the baseline (issue #370).
    if (expectedPrice != null && (readPrice == null || readPrice.compareTo(expectedPrice) != 0)) {
      return "微店回读未确认商品价格，请核对后重试，商品 ID " + product.getWeidianItemId();
    }
    List<String> expectedImages = ProductSyncSnapshots.images(product);
    if (!expectedImages.isEmpty()
        && (after.images() == null
            || !sameImages(expectedImages, ProductSyncSnapshots.images(after)))) {
      return "微店回读未确认商品图片，请核对后重试，商品 ID " + product.getWeidianItemId();
    }
    Integer readStock = ProductSyncSnapshots.effectiveStock(after, rows);
    if (pushed != null
        && pushed.stockPushed()
        && product.getStock() != null
        && (readStock == null || !Objects.equals(product.getStock(), readStock))) {
      return "微店回读未确认商品库存，请核对后重试，商品 ID " + product.getWeidianItemId();
    }
    if (pushed != null && !modelsMatchPush(after, pushed.plan())) {
      return "微店回读未确认商品型号价格或库存，请核对后重试，商品 ID " + product.getWeidianItemId();
    }
    return null;
  }

  private static boolean attributesReadable(RemoteItem item, List<ProductSkuDO> rows) {
    if (rows.isEmpty()) {
      return true;
    }
    if (ProductSyncSnapshots.modelState(item, rows) != ProductSyncSnapshots.ModelState.MODELS) {
      return false;
    }
    for (RemoteSku sku : item.skus()) {
      if (sku.attributeIds() == null
          || sku.attributeIds().isEmpty()
          || sku.attributes() == null
          || sku.attributes().size() != sku.attributeIds().size()) {
        return false;
      }
      for (ItemAttribute attribute : sku.attributes()) {
        if (attribute == null
            || attribute.name() == null
            || attribute.name().isBlank()
            || attribute.value() == null
            || attribute.value().isBlank()) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * True when the read model list reflects the models this push updated, added and deleted. Only
   * the models that were actually written are checked; models left untouched (ambiguous or
   * unmatchable) keep their previous state.
   */
  private static boolean modelsMatchPush(RemoteItem after, SkuPlan plan) {
    if (plan == null) {
      return true;
    }
    List<RemoteSku> skus = after.skus();
    if (skus == null) {
      return plan.values().isEmpty() && plan.additions().isEmpty() && plan.deletions().isEmpty();
    }
    for (SkuValue value : plan.values()) {
      RemoteSku matched = null;
      for (RemoteSku sku : skus) {
        if (Objects.equals(sku.skuId(), value.skuId())) {
          matched = sku;
          break;
        }
      }
      if (matched == null
          || !samePrice(matched.price(), value.price())
          || !Objects.equals(matched.stock(), value.stock())
          || (value.merchantCode() != null
              && !value.merchantCode().equals(Objects.toString(matched.merchantCode(), "")))) {
        return false;
      }
    }
    for (SkuAddition addition : plan.additions()) {
      String key = ProductSkuKey.of(addition.attributes());
      boolean found = false;
      for (RemoteSku sku : skus) {
        if (ProductSyncSnapshots.storable(sku)
            && ProductSkuKey.of(sku.attributes()).equals(key)
            && samePrice(sku.price(), addition.price())
            && Objects.equals(sku.stock(), addition.stock())
            && (addition.merchantCode() == null
                || addition.merchantCode().equals(Objects.toString(sku.merchantCode(), "")))) {
          found = true;
          break;
        }
      }
      if (!found) {
        return false;
      }
    }
    for (Long deletedId : plan.deletions()) {
      for (RemoteSku sku : skus) {
        if (Objects.equals(sku.skuId(), deletedId)) {
          return false;
        }
      }
    }
    return true;
  }

  private static boolean samePrice(BigDecimal left, BigDecimal right) {
    return left == null ? right == null : right != null && left.compareTo(right) == 0;
  }

  /** Weidian reads upgrade http image addresses to https (task 131); compare both sides so. */
  private static boolean sameImages(List<String> expected, List<String> read) {
    if (expected.size() != read.size()) {
      return false;
    }
    for (int i = 0; i < expected.size(); i++) {
      String left = expected.get(i);
      String right = read.get(i);
      if (left != null && left.startsWith("http://")) {
        left = "https://" + left.substring("http://".length());
      }
      if (!Objects.equals(left, right)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Confirms a copy's sale status after the push. Weidian may return the old status briefly, so
   * poll until it reflects the system status.
   */
  private void confirmCopyStatus(ProductDO product, ProductSyncTaskItemDO copy, RemoteItem remote) {
    confirmStatus(
        product, copy.getShopId(), copy.getWeidianItemId(), remote, "微店回读未确认子商品上下架状态，请核对后重试");
  }

  /**
   * Polls until the reread shows the system sale status. Weidian reads and writes are eventually
   * consistent, so an unchanged or missing status is retried before failing the detail.
   */
  private void confirmStatus(
      ProductDO product,
      long shopId,
      String weidianItemId,
      RemoteItem remote,
      String failureMessage) {
    if (product.getStatus() == null
        || Objects.equals(product.getStatus(), ProductSyncSnapshots.status(remote))) {
      return;
    }
    for (int attempt = 0; attempt < REREAD_ATTEMPTS; attempt++) {
      RemoteItem after = read(shopId, weidianItemId, remote.attrListJson());
      if (Objects.equals(product.getStatus(), ProductSyncSnapshots.status(after))) {
        return;
      }
      if (attempt + 1 < REREAD_ATTEMPTS) {
        pauseBeforeReread();
      }
    }
    throw new IllegalStateException(failureMessage);
  }

  private void pauseBeforeReread() {
    if (rereadDelay.isZero() || rereadDelay.isNegative()) {
      return;
    }
    try {
      Thread.sleep(rereadDelay.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("微店回读被中断，请稍后重试", e);
    }
  }

  /**
   * Pushes one copy and reconciles its model structure with the system (ADR-041 §4 "型号对应"): matched
   * models take the system price and stock, models only the source has are added with the copy's
   * own attribute ids, and models only the copy has are deleted. A model whose attributes cannot be
   * keyed is left untouched and named in the detail's remark; a Weidian refusal of an add or delete
   * fails the detail with a reason that says the structure needs manual work.
   */
  private String pushCopy(ProductDO product, RemoteItem remote, List<DetailContent> detail) {
    List<ProductSkuDO> rows = skuRows(product.getId());
    requireWritableModels(remote);
    // A read without a model list is not "the copy has no models": reconcile nothing (task 168).
    SkuPlan plan = skuPlan(rows, remote.skus(), false);
    if (kolItems.registryEnabled()
        && (!plan.additions().isEmpty()
            || !plan.deletions().isEmpty()
            || plan.remark() != null
            || plan.values().size() != rows.size())) {
      throw new IllegalStateException("子商品规格已变化，请重新核验后同步");
    }
    ItemValues values = values(product, rows, plan.values());
    if (detailNeedsWrite(remote, detail)) {
      weidian.updateWithDetail(remote, values, detail);
    } else {
      weidian.update(remote, values);
    }
    for (SkuAddition addition : plan.additions()) {
      changeSku(() -> weidian.addSku(remote, addition));
    }
    for (Long skuId : plan.deletions()) {
      changeSku(() -> weidian.deleteSku(remote.shopId(), remote.itemId(), skuId));
    }
    if (ProductSyncSnapshots.pushesItemStock(remote, rows) && product.getStock() != null) {
      weidian.updateStock(remote.shopId(), remote.itemId(), product.getStock());
    }
    return plan.remark();
  }

  private void pushDetailOnly(RemoteItem remote, List<DetailContent> detail) {
    if (detail == null) {
      throw new IllegalStateException("Source product detail is unavailable");
    }
    if (!detailNeedsWrite(remote, detail)) {
      return;
    }
    requireWritableModels(remote);
    if (remote.onSale() == null) {
      throw new IllegalStateException("Copy sale status could not be read");
    }
    weidian.updateWithDetail(
        remote,
        new ItemValues(remote.name(), remote.images(), remote.price(), remote.onSale(), List.of()),
        detail);
  }

  private boolean detailNeedsWrite(RemoteItem remote, List<DetailContent> detail) {
    return detail != null && !detail.equals(weidian.readDetail(remote).orElse(null));
  }

  /**
   * A read whose model list cannot be keyed or lacks price/stock must not reach a write: the update
   * carries the full current model list, and Weidian rejects it with 200053 when its attribute
   * definitions cannot be resolved.
   */
  private static void requireWritableModels(RemoteItem remote) {
    List<RemoteSku> skus = remote.skus();
    if (skus != null
        && !skus.isEmpty()
        && skus.stream().noneMatch(ProductSyncSnapshots::storable)) {
      throw new IllegalStateException(ATTRIBUTE_READ_ANOMALY);
    }
  }

  private ItemValues values(ProductDO product, List<ProductSkuDO> rows, List<SkuValue> skus) {
    List<String> images = ProductSyncSnapshots.images(product);
    if (images.isEmpty()) {
      throw new IllegalStateException(IMAGE_MISSING);
    }
    if (product.getName() == null || product.getName().isBlank()) {
      throw new IllegalStateException("商品名称为空，无法同步到微店");
    }
    boolean skuProduct = !rows.isEmpty();
    return new ItemValues(
        product.getName(),
        images,
        skuProduct ? lowestSkuPrice(rows) : product.getPrice(),
        product.getStatus() != null && product.getStatus() == 1,
        skus);
  }

  /** The item-level price of a product with models is the lowest model price (ADR-041 §1). */
  private static BigDecimal lowestSkuPrice(List<ProductSkuDO> rows) {
    return rows.stream().map(ProductSkuDO::getPrice).min(Comparator.naturalOrder()).orElseThrow();
  }

  /** System price and stock of every model that the read target also has, by composition. */
  private static List<SkuValue> skuValues(List<ProductSkuDO> rows, List<RemoteSku> remoteSkus) {
    if (rows.isEmpty() || remoteSkus == null) {
      return List.of();
    }
    Map<String, RemoteSku> byKey = remoteByKey(remoteSkus);
    List<SkuValue> values = new ArrayList<>();
    for (ProductSkuDO row : rows) {
      RemoteSku match = byKey.get(row.getAttrKey());
      if (match != null && match.skuId() != null) {
        values.add(new SkuValue(match.skuId(), row.getPrice(), row.getStock()));
      }
    }
    return values;
  }

  /** Read models that can be named by attribute combination; unkeyable ones are left out. */
  private static Map<String, RemoteSku> remoteByKey(List<RemoteSku> remoteSkus) {
    Map<String, RemoteSku> byKey = new LinkedHashMap<>();
    for (RemoteSku sku : remoteSkus) {
      if (!ProductSyncSnapshots.storable(sku)) {
        continue;
      }
      byKey.putIfAbsent(ProductSkuKey.of(sku.attributes()), sku);
    }
    return byKey;
  }

  /**
   * The copy changes of one round. A read without a model list reconciles nothing (ADR-041 §9 row
   * 3); a combination Weidian returned twice is ambiguous and is left untouched.
   */
  private static SkuPlan skuPlan(
      List<ProductSkuDO> rows, List<RemoteSku> remoteSkus, boolean source) {
    List<SkuValue> values = new ArrayList<>();
    List<SkuAddition> additions = new ArrayList<>();
    List<Long> deletions = new ArrayList<>();
    List<String> notes = new ArrayList<>();
    if (remoteSkus == null) {
      return new SkuPlan(values, additions, deletions, null);
    }
    Map<String, RemoteSku> byKey = new LinkedHashMap<>();
    Set<String> ambiguous = new HashSet<>();
    for (RemoteSku sku : remoteSkus) {
      if (!ProductSyncSnapshots.storable(sku)) {
        notes.add(UNMATCHED_MODEL + "（微店属性不完整）：" + describe(sku));
        continue;
      }
      String key = ProductSkuKey.of(sku.attributes());
      if (byKey.putIfAbsent(key, sku) != null) {
        ambiguous.add(key);
        notes.add(UNMATCHED_MODEL + "（微店有两个型号属性组合相同）：" + key);
      }
    }
    Set<String> systemKeys = new HashSet<>();
    for (ProductSkuDO row : rows) {
      systemKeys.add(row.getAttrKey());
      if (ambiguous.contains(row.getAttrKey())) {
        continue;
      }
      RemoteSku match = byKey.get(row.getAttrKey());
      if (match != null) {
        if (match.skuId() == null) {
          notes.add(UNMATCHED_MODEL + "（微店缺少型号 ID，无法更新）：" + row.getAttrKey());
        } else {
          values.add(
              new SkuValue(
                  match.skuId(),
                  row.getPrice(),
                  row.getStock(),
                  source ? row.getMerchantCode() : null));
        }
        continue;
      }
      List<ItemAttribute> attributes = ProductSkuKey.attributes(row.getAttrValues());
      if (attributes.isEmpty()) {
        notes.add(UNMATCHED_MODEL + "（系统型号属性不完整，无法新增）：" + row.getAttrKey());
      } else {
        additions.add(
            new SkuAddition(
                attributes, row.getPrice(), row.getStock(), source ? row.getMerchantCode() : null));
      }
    }
    for (RemoteSku sku : remoteSkus) {
      if (!ProductSyncSnapshots.storable(sku)) {
        continue;
      }
      String key = ProductSkuKey.of(sku.attributes());
      if (ambiguous.contains(key) || systemKeys.contains(key)) {
        continue;
      }
      if (sku.skuId() == null) {
        notes.add(UNMATCHED_MODEL + "（微店缺少型号 ID，无法删除）：" + key);
      } else {
        deletions.add(sku.skuId());
      }
    }
    return new SkuPlan(
        values,
        additions,
        deletions,
        notes.isEmpty() ? null : ProductSyncTasks.truncate(String.join("；", notes), ERROR_MAX));
  }

  private static String describe(RemoteSku sku) {
    if (sku.attributes() == null || sku.attributes().isEmpty()) {
      return sku.skuId() == null ? "未知型号" : "skuId=" + sku.skuId();
    }
    return sku.attributes().stream()
        .map(attribute -> attribute.name() + ":" + attribute.value())
        .collect(Collectors.joining(","));
  }

  /**
   * Runs one add/delete. A retryable Weidian failure is rethrown so the detail backs off; anything
   * else becomes a failure that says the model structure needs manual work (ADR-041 §4).
   */
  private void changeSku(Runnable call) {
    try {
      call.run();
    } catch (RuntimeException e) {
      if (weidian.retryable(e)) {
        throw e;
      }
      if (e instanceof BusinessException be && be.hasCustomMessage()) {
        throw new IllegalStateException(message(e), e);
      }
      throw new IllegalStateException(SKU_STRUCTURE_UNSUPPORTED + "：" + message(e), e);
    }
  }

  private record SkuPlan(
      List<SkuValue> values, List<SkuAddition> additions, List<Long> deletions, String remark) {}

  private record SourcePush(String remark, SkuPlan plan, boolean stockPushed) {}

  /**
   * Reads one target item. {@code knownAttrListJson} is the baseline's attrList when there is one
   * (source product); a copy has no stored baseline, so its last attrList seen by this process is
   * used instead. The response's own attrList always wins and refreshes that cache (ADR-041 §6).
   */
  RemoteItem read(long shopId, String weidianItemId, String knownAttrListJson) {
    String cacheKey = shopId + "/" + weidianItemId;
    String known = knownAttrListJson != null ? knownAttrListJson : knownAttrLists.get(cacheKey);
    var probed =
        known == null
            ? weidian.probe(shopId, weidianItemId)
            : weidian.probe(shopId, weidianItemId, known);
    RemoteItem remote =
        probed
            .filter(RemoteItem::sellerConfirmed)
            .orElseThrow(() -> new IllegalStateException(ITEM_MISSING));
    if (remote.attrListJson() != null) {
      knownAttrLists.put(cacheKey, remote.attrListJson());
    }
    return remote;
  }

  /** Bounded LRU cache keyed by shop and item id, so one item never borrows another's list. */
  static final class BoundedAttrListCache {
    private final LinkedHashMap<String, String> entries;

    BoundedAttrListCache(int limit) {
      int max = Math.max(1, limit);
      this.entries =
          new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
              return size() > max;
            }
          };
    }

    synchronized String get(String key) {
      return entries.get(key);
    }

    synchronized void put(String key, String value) {
      entries.put(key, value);
    }

    synchronized int size() {
      return entries.size();
    }
  }

  private void requireShop(long shopId, String disabled, String unauthorized) {
    try {
      shops.requireEnabled(shopId);
    } catch (BusinessException e) {
      throw new IllegalStateException(disabled, e);
    }
    if (!copies.isShopAuthorized(shopId)) {
      throw new IllegalStateException(unauthorized);
    }
  }

  private Outcome failure(ProductSyncTaskItemDO item, RuntimeException error, boolean source) {
    if (weidian.retryable(error)) {
      if (source) {
        refreshSourceBaselineBeforeRetry(item);
      }
      retry(item, error);
      return Outcome.RETRY;
    }
    LOG.warn("Product sync detail {} failed: {}", item.getId(), error.getClass().getSimpleName());
    fail(item, message(error), source);
    return Outcome.FAILED;
  }

  private void conflict(
      ProductSyncTaskDO task,
      ProductDO product,
      ProductSyncStateDO state,
      ProductSyncTaskItemDO source,
      RemoteItem remote) {
    String snapshot = ProductSyncSnapshots.of(remote, skuRows(product.getId()));
    List<ProductSyncTaskItemDO> details = items.listByTask(task.getId());
    tx.executeWithoutResult(
        status -> {
          ProductSyncStateDO locked = states.lockByProduct(product.getId());
          if (locked == null) {
            return;
          }
          book.markConflict(
              product, locked, task, details, source, snapshot, ProductSyncService.CONFLICT_FOUND);
        });
    LOG.info("Product {} hit a sync conflict in task {}", product.getId(), task.getId());
  }

  /** Strategy A: refresh the source baseline after a partial write before a retryable failure. */
  private void refreshSourceBaselineBeforeRetry(ProductSyncTaskItemDO item) {
    try {
      ProductSyncStateDO state = state(item.getProductId());
      RemoteItem remote =
          read(
              item.getShopId(),
              item.getWeidianItemId(),
              state == null ? null : ProductSyncSnapshots.knownAttrList(state.getRemoteSnapshot()));
      List<ProductSkuDO> rows = skuRows(item.getProductId());
      if (!attributesReadable(remote, rows)) {
        return;
      }
      String baseline = ProductSyncSnapshots.of(remote, rows);
      Instant now = Instant.now();
      tx.executeWithoutResult(
          status -> {
            states.lockByProduct(item.getProductId());
            states.update(
                null,
                new LambdaUpdateWrapper<ProductSyncStateDO>()
                    .eq(ProductSyncStateDO::getProductId, item.getProductId())
                    .set(
                        ProductSyncStateDO::getRemoteSnapshot,
                        baseline,
                        "typeHandler=" + JsonbStringTypeHandler.class.getName())
                    .set(ProductSyncStateDO::getUpdateTime, now));
          });
    } catch (RuntimeException e) {
      LOG.warn("Source item {} retry baseline refresh failed", item.getId());
    }
  }

  private void recordSuccess(
      ProductSyncTaskItemDO item, Long revision, String baseline, String remark) {
    Instant now = Instant.now();
    tx.executeWithoutResult(
        status -> {
          if (baseline != null) {
            // The baseline update must happen under the state row lock, like every other writer.
            states.lockByProduct(item.getProductId());
          }
          items.update(
              null,
              new LambdaUpdateWrapper<ProductSyncTaskItemDO>()
                  .eq(ProductSyncTaskItemDO::getId, item.getId())
                  .set(ProductSyncTaskItemDO::getStatus, ProductSyncTasks.ITEM_SUCCESS)
                  .set(ProductSyncTaskItemDO::getPushedRevision, revision)
                  .set(ProductSyncTaskItemDO::getErrorMessage, null)
                  .set(ProductSyncTaskItemDO::getRemark, remark)
                  .set(ProductSyncTaskItemDO::getFinishedAt, now)
                  .set(ProductSyncTaskItemDO::getUpdateTime, now));
          if (baseline != null) {
            states.update(
                null,
                new LambdaUpdateWrapper<ProductSyncStateDO>()
                    .eq(ProductSyncStateDO::getProductId, item.getProductId())
                    .set(
                        ProductSyncStateDO::getRemoteSnapshot,
                        baseline,
                        "typeHandler=" + JsonbStringTypeHandler.class.getName())
                    .set(ProductSyncStateDO::getUpdateTime, now));
          }
          touchTask(item.getTaskId(), now);
        });
  }

  private void retry(ProductSyncTaskItemDO item, RuntimeException error) {
    Instant now = Instant.now();
    int attempts = (item.getAttempts() == null ? 0 : item.getAttempts()) + 1;
    Instant next = now.plus(backoff(attempts));
    items.update(
        null,
        new LambdaUpdateWrapper<ProductSyncTaskItemDO>()
            .eq(ProductSyncTaskItemDO::getId, item.getId())
            .set(ProductSyncTaskItemDO::getStatus, ProductSyncTasks.ITEM_PENDING)
            .set(ProductSyncTaskItemDO::getNextAttemptAt, next)
            .set(ProductSyncTaskItemDO::getErrorMessage, message(error))
            .set(ProductSyncTaskItemDO::getUpdateTime, now));
    touchTask(item.getTaskId(), now);
  }

  private void fail(ProductSyncTaskItemDO item, String message, boolean source) {
    Instant now = Instant.now();
    items.update(
        null,
        new LambdaUpdateWrapper<ProductSyncTaskItemDO>()
            .eq(ProductSyncTaskItemDO::getId, item.getId())
            .set(ProductSyncTaskItemDO::getStatus, ProductSyncTasks.ITEM_FAILED)
            .set(
                ProductSyncTaskItemDO::getErrorMessage,
                ProductSyncTasks.truncate(message, ERROR_MAX))
            .set(ProductSyncTaskItemDO::getFinishedAt, now)
            .set(ProductSyncTaskItemDO::getUpdateTime, now));
    touchTask(item.getTaskId(), now);
    if (source) {
      LOG.warn("Source item of product {} could not be pushed", item.getProductId());
    }
  }

  private void skip(ProductSyncTaskItemDO item, String reason) {
    Instant now = Instant.now();
    items.update(
        null,
        new LambdaUpdateWrapper<ProductSyncTaskItemDO>()
            .eq(ProductSyncTaskItemDO::getId, item.getId())
            .set(ProductSyncTaskItemDO::getStatus, ProductSyncTasks.ITEM_SKIPPED)
            .set(ProductSyncTaskItemDO::getRemark, ProductSyncTasks.truncate(reason, ERROR_MAX))
            .set(ProductSyncTaskItemDO::getFinishedAt, now)
            .set(ProductSyncTaskItemDO::getUpdateTime, now));
  }

  private void skipRemainingCopies(ProductSyncTaskDO task, String reason) {
    Instant now = Instant.now();
    for (ProductSyncTaskItemDO row : items.listByTask(task.getId())) {
      if (!ProductSyncTasks.COPY.equals(row.getTargetType())
          || ProductSyncTasks.terminal(row.getStatus())) {
        continue;
      }
      items.update(
          null,
          new LambdaUpdateWrapper<ProductSyncTaskItemDO>()
              .eq(ProductSyncTaskItemDO::getId, row.getId())
              .set(ProductSyncTaskItemDO::getStatus, ProductSyncTasks.ITEM_SKIPPED)
              .set(ProductSyncTaskItemDO::getRemark, reason)
              .set(ProductSyncTaskItemDO::getFinishedAt, now)
              .set(ProductSyncTaskItemDO::getUpdateTime, now));
    }
  }

  private void failWholeTask(
      ProductSyncTaskDO task, List<ProductSyncTaskItemDO> details, String reason) {
    Instant now = Instant.now();
    tx.executeWithoutResult(status -> failWholeTaskInTx(task, details, reason, now));
  }

  private void failWholeTaskInTx(
      ProductSyncTaskDO task, List<ProductSyncTaskItemDO> details, String reason, Instant now) {
    for (ProductSyncTaskItemDO row : details) {
      if (ProductSyncTasks.terminal(row.getStatus())) {
        continue;
      }
      boolean source = ProductSyncTasks.SOURCE.equals(row.getTargetType());
      items.update(
          null,
          new LambdaUpdateWrapper<ProductSyncTaskItemDO>()
              .eq(ProductSyncTaskItemDO::getId, row.getId())
              .set(
                  ProductSyncTaskItemDO::getStatus,
                  source ? ProductSyncTasks.ITEM_FAILED : ProductSyncTasks.ITEM_SKIPPED)
              .set(
                  source
                      ? ProductSyncTaskItemDO::getErrorMessage
                      : ProductSyncTaskItemDO::getRemark,
                  reason)
              .set(ProductSyncTaskItemDO::getFinishedAt, now)
              .set(ProductSyncTaskItemDO::getUpdateTime, now));
    }
    tasks.update(
        null,
        new LambdaUpdateWrapper<ProductSyncTaskDO>()
            .eq(ProductSyncTaskDO::getId, task.getId())
            .set(ProductSyncTaskDO::getStatus, ProductSyncTasks.TASK_FAILED)
            .set(ProductSyncTaskDO::getErrorMessage, ProductSyncTasks.truncate(reason, ERROR_MAX))
            .set(ProductSyncTaskDO::getFinishedAt, now)
            .set(ProductSyncTaskDO::getUpdateTime, now));
    states.update(
        null,
        new LambdaUpdateWrapper<ProductSyncStateDO>()
            .eq(ProductSyncStateDO::getProductId, task.getProductId())
            .set(ProductSyncStateDO::getSyncStatus, ProductSyncTasks.FAILED)
            .set(ProductSyncStateDO::getLastTaskId, task.getId())
            .set(ProductSyncStateDO::getLastError, ProductSyncTasks.truncate(reason, ERROR_MAX))
            .set(ProductSyncStateDO::getUpdateTime, now));
  }

  private void finish(ProductSyncTaskDO task, ProductDO product) {
    List<ProductSyncTaskItemDO> details = items.listByTask(task.getId());
    if (details.stream().anyMatch(row -> !ProductSyncTasks.terminal(row.getStatus()))) {
      return;
    }
    tx.executeWithoutResult(
        status -> {
          ProductSyncStateDO locked = states.lockByProduct(product.getId());
          if (locked == null) {
            return;
          }
          book.finish(product, locked, task, details);
        });
  }

  /** Claims an unfinished task by bumping {@code update_time}; the same rule as a detail claim. */
  private boolean claimTask(ProductSyncTaskDO task, Instant now) {
    Instant leaseExpired = now.minus(claimLease);
    int updated =
        tasks.update(
            null,
            new LambdaUpdateWrapper<ProductSyncTaskDO>()
                .eq(ProductSyncTaskDO::getId, task.getId())
                .in(
                    ProductSyncTaskDO::getStatus,
                    List.of(ProductSyncTasks.TASK_PENDING, ProductSyncTasks.TASK_PROCESSING))
                .and(
                    where ->
                        where
                            .eq(ProductSyncTaskDO::getUpdateTime, task.getUpdateTime())
                            .or()
                            .lt(ProductSyncTaskDO::getUpdateTime, leaseExpired))
                .set(ProductSyncTaskDO::getStatus, ProductSyncTasks.TASK_PROCESSING)
                .set(task.getStartedAt() == null, ProductSyncTaskDO::getStartedAt, now)
                .set(ProductSyncTaskDO::getUpdateTime, now));
    return updated == 1;
  }

  /** Claims a pending detail, or one whose worker died and whose lease expired. */
  boolean claimItem(ProductSyncTaskItemDO item) {
    Instant now = Instant.now();
    Instant leaseExpired = now.minus(claimLease);
    int updated =
        items.update(
            null,
            new LambdaUpdateWrapper<ProductSyncTaskItemDO>()
                .eq(ProductSyncTaskItemDO::getId, item.getId())
                .in(
                    ProductSyncTaskItemDO::getStatus,
                    List.of(ProductSyncTasks.ITEM_PENDING, ProductSyncTasks.ITEM_PROCESSING))
                // A detail waiting for its backoff must not be claimed early.
                .and(
                    where ->
                        where
                            .isNull(ProductSyncTaskItemDO::getNextAttemptAt)
                            .or()
                            .le(ProductSyncTaskItemDO::getNextAttemptAt, now))
                .and(
                    where ->
                        where
                            .eq(ProductSyncTaskItemDO::getUpdateTime, item.getUpdateTime())
                            .or()
                            .lt(ProductSyncTaskItemDO::getUpdateTime, leaseExpired))
                .set(ProductSyncTaskItemDO::getStatus, ProductSyncTasks.ITEM_PROCESSING)
                .set(
                    ProductSyncTaskItemDO::getAttempts,
                    (item.getAttempts() == null ? 0 : item.getAttempts()) + 1)
                .set(item.getStartedAt() == null, ProductSyncTaskItemDO::getStartedAt, now)
                .set(ProductSyncTaskItemDO::getUpdateTime, now));
    return updated == 1;
  }

  private void touchTask(Long taskId, Instant now) {
    tasks.update(
        null,
        new LambdaUpdateWrapper<ProductSyncTaskDO>()
            .eq(ProductSyncTaskDO::getId, taskId)
            .set(ProductSyncTaskDO::getUpdateTime, now));
  }

  /** Delay before the next try after {@code attempts} failures (the value already incremented). */
  static Duration backoff(int attempts) {
    return switch (attempts) {
      case 1 -> Duration.ofSeconds(10);
      case 2 -> Duration.ofSeconds(30);
      case 3 -> Duration.ofMinutes(1);
      case 4 -> Duration.ofMinutes(5);
      default -> Duration.ofMinutes(10);
    };
  }

  /** Operator-facing Chinese reason that never carries a token or secret. */
  static String message(Throwable error) {
    if (error instanceof BusinessException be) {
      String text =
          be.hasCustomMessage() ? be.getMessage() : ProductLinkMessages.zh(be.getErrorCode());
      return ProductSyncTasks.truncate(text, ERROR_MAX);
    }
    String text = error.getMessage();
    if (text == null || text.isBlank()) {
      return UNKNOWN_FAILURE;
    }
    String lower = text.toLowerCase();
    if (lower.contains("token") || lower.contains("secret")) {
      return UNKNOWN_FAILURE;
    }
    return ProductSyncTasks.truncate(text, ERROR_MAX);
  }

  private Set<Long> enabledTenants() {
    return TenantScope.callSystem(
        "product sync reads enabled companies", () -> Set.copyOf(tenants.enabledTenantIds()));
  }

  private ProductSyncStateDO state(Long productId) {
    return states.selectOne(
        new LambdaQueryWrapper<ProductSyncStateDO>()
            .eq(ProductSyncStateDO::getProductId, productId));
  }

  private List<ProductSkuDO> skuRows(Long productId) {
    return skus.selectList(
        new LambdaQueryWrapper<ProductSkuDO>()
            .eq(ProductSkuDO::getProductId, productId)
            .orderByAsc(ProductSkuDO::getSort, ProductSkuDO::getId));
  }

  private static boolean unfinished(String status) {
    return ProductSyncTasks.TASK_PENDING.equals(status)
        || ProductSyncTasks.TASK_PROCESSING.equals(status);
  }

  private static ThreadFactory namedThreads() {
    AtomicInteger sequence = new AtomicInteger();
    return work -> {
      Thread thread = new Thread(work, "product-sync-" + sequence.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  private enum Outcome {
    OK,
    RETRY,
    FAILED,
    STOP
  }
}
