package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.tcrm.admin.product.api.WeidianItemCopyApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi;
import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemValues;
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
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.system.api.EnabledTenantApi;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
  private final ExecutorService executor;
  private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();
  private final AtomicBoolean scheduled = new AtomicBoolean(true);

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
            new ThreadPoolExecutor.CallerRunsPolicy()));
  }

  /** Test constructor with an injected executor. */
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
      ExecutorService executor) {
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
    this.executor = executor;
  }

  /** False stops the scheduled poll; tests drive {@link #processTask} themselves. */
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
          () -> {
            try {
              processTask(taskId, enabled);
            } finally {
              inFlight.remove(taskId);
            }
          });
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
    if (product == null) {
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
      Outcome outcome = processCopy(task, product, copy);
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
      RemoteItem remote = read(source.getShopId(), source.getWeidianItemId());
      // Conflict detection compares the read values with the baseline before any write (ADR-041
      // §6).
      if (!ProductSyncSnapshots.matchesBaseline(state.getRemoteSnapshot(), remote)) {
        conflict(task, product, state, source, remote);
        return Outcome.STOP;
      }
      push(product, remote);
      // A successful source push re-reads the item and refreshes the baseline (ADR-041 §4 step 6).
      String baseline = null;
      try {
        baseline =
            weidian
                .probe(source.getShopId(), source.getWeidianItemId())
                .filter(RemoteItem::sellerConfirmed)
                .map(item -> ProductSyncSnapshots.of(item, skuRows(product.getId())))
                .orElse(null);
      } catch (RuntimeException e) {
        LOG.warn("Source item {} pushed but its baseline re-read failed", source.getId());
      }
      recordSuccess(source, pushedRevision, baseline);
      return Outcome.OK;
    } catch (RuntimeException e) {
      return failure(source, e, true);
    }
  }

  private Outcome processCopy(
      ProductSyncTaskDO task, ProductDO product, ProductSyncTaskItemDO copy) {
    if (!claimItem(copy)) {
      // Backing off or owned by another worker: let the other due copies of this round proceed.
      return Outcome.OK;
    }
    try {
      KolItemDO mapping = kolItems.selectById(copy.getKolItemId());
      if (mapping == null || mapping.getValidTo() != null) {
        skip(copy, COPY_GONE);
        touchTask(task.getId(), Instant.now());
        return Outcome.OK;
      }
      requireShop(copy.getShopId(), COPY_SHOP_DISABLED, COPY_SHOP_UNAUTHORIZED);
      RemoteItem remote = read(copy.getShopId(), copy.getWeidianItemId());
      // Read the revision right before the push, so an edit made while pushing stays behind.
      ProductSyncStateDO before = state(product.getId());
      Long pushedRevision = before == null ? null : before.getRevision();
      push(product, remote);
      recordSuccess(copy, pushedRevision, null);
      return Outcome.OK;
    } catch (RuntimeException e) {
      return failure(copy, e, false);
    }
  }

  /**
   * Builds the update from the read item with the synchronised fields replaced by the system values
   * (ADR-041 §4 step 4). Items without SKUs get the extra stock call; a product with SKUs keeps the
   * model prices and stocks of the target (task 170 owns model edits).
   */
  private void push(ProductDO product, RemoteItem remote) {
    List<String> images = ProductSyncSnapshots.images(product);
    if (images.isEmpty()) {
      throw new IllegalStateException(IMAGE_MISSING);
    }
    if (product.getName() == null || product.getName().isBlank()) {
      throw new IllegalStateException("商品名称为空，无法同步到微店");
    }
    boolean skuProduct = !skuRows(product.getId()).isEmpty();
    List<RemoteSku> remoteSkus = remote.skus();
    ItemValues values =
        new ItemValues(
            product.getName(),
            images,
            skuProduct ? remote.price() : product.getPrice(),
            product.getStatus() != null && product.getStatus() == 1,
            List.of());
    weidian.update(remote, values);
    if (!skuProduct && remoteSkus != null && remoteSkus.isEmpty() && product.getStock() != null) {
      weidian.updateStock(remote.shopId(), remote.itemId(), product.getStock());
    }
  }

  private RemoteItem read(long shopId, String weidianItemId) {
    return weidian
        .probe(shopId, weidianItemId)
        .filter(RemoteItem::sellerConfirmed)
        .orElseThrow(() -> new IllegalStateException(ITEM_MISSING));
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

  private void recordSuccess(ProductSyncTaskItemDO item, Long revision, String baseline) {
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
        new LambdaQueryWrapper<ProductSkuDO>().eq(ProductSkuDO::getProductId, productId));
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
