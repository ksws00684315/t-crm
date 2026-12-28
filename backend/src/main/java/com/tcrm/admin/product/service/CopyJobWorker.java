package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.tcrm.admin.kol.api.CopyTokenApi;
import com.tcrm.admin.kol.api.KolApi;
import com.tcrm.admin.product.api.KolItemChangedEvent;
import com.tcrm.admin.product.api.WeidianItemCopyApi;
import com.tcrm.admin.product.api.WeidianItemCopyApi.CopyResult;
import com.tcrm.admin.product.mapper.CopyJobItemMapper;
import com.tcrm.admin.product.mapper.CopyJobMapper;
import com.tcrm.admin.product.mapper.KolItemMapper;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ShopMapper;
import com.tcrm.admin.product.model.CopyJobDO;
import com.tcrm.admin.product.model.CopyJobItemDO;
import com.tcrm.admin.product.model.KolItemDO;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.shared.TransactionalEvents;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Bounded pool that processes copy-job items sequentially within each job (task 17b). On restart,
 * unfinished jobs are resumed (pending items kept); see {@link #run}.
 */
@Component
public class CopyJobWorker implements ApplicationRunner {
  private static final Logger LOG = LoggerFactory.getLogger(CopyJobWorker.class);

  private final CopyJobMapper jobs;
  private final CopyJobItemMapper items;
  private final ShopMapper shops;
  private final ShopService shopService;
  private final ProductMapper products;
  private final KolItemMapper kolItems;
  private final ProductCodeGenerator codes;
  private final CopyTokenApi tokens;
  private final KolApi kols;
  private final WeidianItemCopyApi copies;
  private final CopyJobProgress progress;
  private final ApplicationEventPublisher events;
  private final TransactionTemplate tx;
  private final ExecutorService executor;

  @Autowired
  public CopyJobWorker(
      CopyJobMapper jobs,
      CopyJobItemMapper items,
      ShopMapper shops,
      ShopService shopService,
      ProductMapper products,
      KolItemMapper kolItems,
      ProductCodeGenerator codes,
      CopyTokenApi tokens,
      KolApi kols,
      WeidianItemCopyApi copies,
      CopyJobProgress progress,
      ApplicationEventPublisher events,
      TransactionTemplate tx,
      @Value("${crm.product-links.worker-threads:2}") int threads,
      @Value("${crm.product-links.worker-queue:200}") int queue) {
    this.jobs = jobs;
    this.items = items;
    this.shops = shops;
    this.shopService = shopService;
    this.products = products;
    this.kolItems = kolItems;
    this.codes = codes;
    this.tokens = tokens;
    this.kols = kols;
    this.copies = copies;
    this.progress = progress;
    this.events = events;
    this.tx = tx;
    this.executor =
        new ThreadPoolExecutor(
            Math.max(1, threads),
            Math.max(1, threads),
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(Math.max(1, queue)),
            namedThreads(),
            new ThreadPoolExecutor.CallerRunsPolicy());
  }

  /** Test constructor with an injected executor. */
  CopyJobWorker(
      CopyJobMapper jobs,
      CopyJobItemMapper items,
      ShopMapper shops,
      ProductMapper products,
      KolItemMapper kolItems,
      ProductCodeGenerator codes,
      CopyTokenApi tokens,
      KolApi kols,
      WeidianItemCopyApi copies,
      CopyJobProgress progress,
      ApplicationEventPublisher events,
      TransactionTemplate tx,
      ExecutorService executor) {
    this.jobs = jobs;
    this.items = items;
    this.shops = shops;
    this.shopService = null;
    this.products = products;
    this.kolItems = kolItems;
    this.codes = codes;
    this.tokens = tokens;
    this.kols = kols;
    this.copies = copies;
    this.progress = progress;
    this.events = events;
    this.tx = tx;
    this.executor = executor;
  }

  public void submit(long jobId) {
    executor.execute(com.tcrm.admin.shared.TraceTask.capture(() -> processJob(jobId)));
  }

  @Override
  public void run(ApplicationArguments args) {
    List<Long> pending =
        TenantScope.callSystem(
            "resume unfinished copy jobs after restart", () -> jobs.listProcessingIds(500));
    for (Long id : pending) {
      LOG.info("Resuming copy job {}", id);
      submit(id);
    }
  }

  @PreDestroy
  public void shutdown() {
    executor.shutdownNow();
  }

  void processJob(long jobId) {
    CopyJobDO job =
        TenantScope.callSystem("load copy job for worker", () -> jobs.selectById(jobId));
    if (job == null || !CopyJobDO.STATUS_PROCESSING.equals(job.getStatus())) {
      return;
    }
    TenantScope.runCompany(job.getTenantId(), () -> processInCompany(job));
  }

  private void processInCompany(CopyJobDO job) {
    List<CopyJobItemDO> pending = items.listPendingByJob(job.getId());
    for (CopyJobItemDO row : pending) {
      try {
        tx.executeWithoutResult(status -> processOne(job, row));
      } catch (MappingPersistException e) {
        LOG.warn(
            "Weidian item {} created for copy job item {} but CRM mapping failed",
            e.weidianItemId(),
            row.getId());
        markFailed(row.getId(), ProductLinkMessages.mappingPersistFailed(e.weidianItemId()), null);
      } catch (RuntimeException e) {
        LOG.warn(
            "Copy job item {} failed: {}",
            row.getId(),
            e instanceof BusinessException be ? be.getErrorCode() : e.getClass().getSimpleName());
        markFailed(row.getId(), failMessage(e), null);
      }
      progress.recountAndMaybeFinish(job.getId());
    }
    progress.recountAndMaybeFinish(job.getId());
  }

  private void processOne(CopyJobDO job, CopyJobItemDO row) {
    CopyJobItemDO fresh = items.selectById(row.getId());
    if (fresh == null || !CopyJobItemDO.STATUS_PENDING.equals(fresh.getStatus())) {
      return;
    }
    if (!ProductLinkService.CHANNEL_WEIDIAN.equals(fresh.getSourceChannel())) {
      markFailed(fresh.getId(), ProductLinkMessages.UNSUPPORTED_CHANNEL, null);
      return;
    }
    if (shopService != null) {
      shopService.requireCopyEligible(job.getTargetShopId(), ProductLinkService.CHANNEL_WEIDIAN);
    }

    if (products.registryEnabled()) {
      ProductDO source = products.registeredSource(fresh.getSourceProductId());
      if (source == null || shopUnavailable(source.getShopId())) {
        markFailed(fresh.getId(), "仅支持复制已登记且店铺启用的母商品", null);
        return;
      }
      ShopDO sourceShop = shops.selectById(source.getShopId());
      if (sourceShop == null || !Boolean.TRUE.equals(sourceShop.getSource())) {
        markFailed(fresh.getId(), ProductLinkMessages.SOURCE_NOT_SOURCE_SHOP, null);
        return;
      }
      copyFor(job, fresh, source.getShopId(), source.getWeidianItemId(), source.getId());
      return;
    }

    // A source ID registered as another KOL's exclusive item is copied from that copy only when
    // the copy's shop is itself an enabled source shop. Otherwise the row fails. Resubmitting
    // this KOL's own exclusive id stays idempotent and does not check the shop.
    KolItemDO exclusive = kolItems.findCurrentByWeidianItem(fresh.getSourceProductId());
    if (exclusive != null) {
      if (exclusive.getKolId() != null && exclusive.getKolId().equals(job.getKolId())) {
        markSkipped(fresh.getId(), exclusive.getWeidianItemId(), null);
        return;
      }
      if (exclusive.getProductId() == null) {
        markFailed(fresh.getId(), ProductLinkMessages.EXCLUSIVE_UNTRACEABLE, null);
        return;
      }
      ProductDO original = products.selectById(exclusive.getProductId());
      if (original == null) {
        markFailed(fresh.getId(), ProductLinkMessages.EXCLUSIVE_UNTRACEABLE, null);
        return;
      }
      ShopDO exclusiveShop = shops.selectById(exclusive.getShopId());
      if (exclusiveShop == null || !Boolean.TRUE.equals(exclusiveShop.getSource())) {
        markFailed(fresh.getId(), ProductLinkMessages.SOURCE_NOT_SOURCE_SHOP, null);
        return;
      }
      if (shopUnavailable(exclusive.getShopId())) {
        markFailed(fresh.getId(), ProductLinkMessages.EXCLUSIVE_SHOP_DISABLED, null);
        return;
      }
      // The physical lock below covers only this copy's key. Concurrent jobs reaching the same
      // original through different sources (its own id vs any of its copies) must also serialize
      // on the original's key, or both pass the mapping check and the loser dies on
      // uk_crm_kol_item_kol_product with an unregistered Weidian copy (2026-11-10 incident shape,
      // fixed by #266 for the direct paths).
      lockLiveKol(job.getKolId());
      if (original.getShopId() != null && original.getWeidianItemId() != null) {
        products.lockShopItem(
            ProductRules.shopItemLockKey(original.getShopId(), original.getWeidianItemId()));
      }
      copyFor(job, fresh, exclusive.getShopId(), exclusive.getWeidianItemId(), original.getId());
      return;
    }

    SourceLookup source = findSource(job.getKolId(), fresh.getSourceProductId());
    if (source.conflict()) {
      markFailed(fresh.getId(), ProductLinkMessages.SOURCE_CONFLICT, null);
      return;
    }
    if (source.incomplete()) {
      markFailed(fresh.getId(), ProductLinkMessages.SOURCE_INCOMPLETE, null);
      return;
    }
    if (source.product() == null) {
      markFailed(fresh.getId(), ProductLinkMessages.SOURCE_NOT_SOURCE_SHOP, null);
      return;
    }
    copyFor(
        job,
        fresh,
        source.product().getShopId(),
        source.product().getWeidianItemId(),
        source.product().getId());
  }

  /** Only enabled shops can serve as the physical copy source. */
  private boolean shopUnavailable(Long shopId) {
    if (shopId == null) {
      return true;
    }
    ShopDO shop = shops.selectById(shopId);
    return shop == null || shop.getStatus() == null || shop.getStatus() != 1;
  }

  /**
   * Copies physical item {@code sourceItemId} in {@code sourceShopId} into the job's target shop
   * and registers the new mapping under {@code productId} (the original product, also for
   * copy-from-copy sources).
   */
  /**
   * Holds the live KOL row lock (FOR UPDATE) before any shop-item advisory lock and mapping write
   * (ADR-043). Acquired after Weidian probe, never before: serializing same-KOL jobs across probe
   * would block concurrent source probes and hold the row lock across external HTTP calls.
   */
  private void lockLiveKol(long kolId) {
    if (!kols.lockKol(kolId)) {
      throw new BusinessException(ErrorCode.KOL_DISABLED, ProductLinkMessages.KOL_DELETED, null);
    }
  }

  private void copyFor(
      CopyJobDO job, CopyJobItemDO row, long sourceShopId, String sourceItemId, long productId) {
    lockLiveKol(job.getKolId());
    // Two jobs can carry the same source item (the spreadsheet was submitted again while the
    // first job was still running, production 2026-11-10). Hold the shop-item lock until this
    // transaction commits, so the second job sees the first one's registration and copy instead
    // of inserting the same product or copying the item twice. Unregistered items already hold
    // this lock from ensureProduct; taking it again in the same transaction is a no-op.
    products.lockShopItem(ProductRules.shopItemLockKey(sourceShopId, sourceItemId));
    KolItemDO existing = kolItems.findCurrentByKolProduct(job.getKolId(), productId);
    if (existing == null && products.registryEnabled()) {
      existing = kolItems.pendingOrVerified(job.getKolId(), sourceItemId);
    }
    if (existing != null) {
      markSkipped(row.getId(), existing.getWeidianItemId(), sourceShopId);
      return;
    }
    if (!tokens.consume(job.getTokenId(), 1)) {
      markFailed(row.getId(), ProductLinkMessages.QUOTA_INSUFFICIENT, sourceShopId);
      return;
    }
    CopyResult copied;
    try {
      copied = copies.copy(sourceShopId, sourceItemId, job.getTargetShopId());
    } catch (RuntimeException e) {
      markFailed(row.getId(), failMessage(e), sourceShopId);
      return;
    }
    String newItemId = copied.newItemId();
    try {
      Instant now = Instant.now();
      KolItemDO neu = new KolItemDO();
      neu.setKolId(job.getKolId());
      neu.setProductId(productId);
      neu.setShopId(job.getTargetShopId());
      neu.setWeidianItemId(newItemId);
      neu.setSource("COPY");
      neu.setValidFrom(now);
      neu.setCreateTime(now);
      neu.setUpdateTime(now);
      neu.setTenantId(job.getTenantId());
      KolItemCodes.insertNew(kolItems, neu);
      if (shops.incrementCurrentItems(job.getTargetShopId(), now) != 1) {
        throw new IllegalStateException("Target shop capacity was exhausted during copy");
      }
      TransactionalEvents.publish(events, new KolItemChangedEvent(job.getKolId(), productId));
      markSuccess(row.getId(), newItemId, copied.detailWarning(), sourceShopId);
    } catch (RuntimeException e) {
      throw new MappingPersistException(newItemId, e);
    }
  }

  /** Enabled source shops only. A product on any other shop is not a copy source. */
  private SourceLookup findSource(long kolId, String weidianItemId) {
    List<ShopDO> sources =
        shops.selectList(new LambdaQueryWrapper<ShopDO>().eq(ShopDO::getStatus, 1)).stream()
            .filter(shop -> Boolean.TRUE.equals(shop.getSource()))
            .toList();
    if (sources.isEmpty()) {
      return SourceLookup.missing();
    }
    List<Long> shopIds = sources.stream().map(ShopDO::getId).toList();
    List<ProductDO> found =
        products.selectList(
            new LambdaQueryWrapper<ProductDO>()
                .eq(ProductDO::getWeidianItemId, weidianItemId)
                .in(ProductDO::getShopId, shopIds));
    if (!found.isEmpty()) {
      long distinctShops = found.stream().map(ProductDO::getShopId).distinct().count();
      if (distinctShops > 1) {
        return SourceLookup.conflicted();
      }
      return SourceLookup.found(found.getFirst());
    }
    // Not registered: probe source shops only. item.get answers for other sellers' items, so a
    // hit counts only when the returned seller id is this source shop.
    List<ProbeHit> confirmed = new ArrayList<>();
    for (ShopDO shop : sources) {
      copies
          .probe(shop.getId(), weidianItemId)
          .filter(WeidianItemCopyApi.ProbedItem::sellerConfirmed)
          .ifPresent(item -> confirmed.add(new ProbeHit(shop, item)));
    }
    if (confirmed.isEmpty()) {
      return SourceLookup.missing();
    }
    if (confirmed.size() > 1) {
      return SourceLookup.conflicted();
    }
    ShopDO shop = confirmed.getFirst().shop();
    WeidianItemCopyApi.ProbedItem hitItem = confirmed.getFirst().item();
    String name = hitItem == null ? null : hitItem.name();
    BigDecimal price = hitItem == null ? null : hitItem.price();
    if (name == null || name.isBlank() || price == null) {
      return SourceLookup.lackingInfo();
    }
    lockLiveKol(kolId);
    ProductDO registered =
        ensureProduct(shop.getId(), weidianItemId, name, price, imageOf(hitItem.imageUrl()));
    return SourceLookup.found(registered);
  }

  /** Keeps an image the product rules accept (https, length); otherwise registers none. */
  private static String imageOf(String url) {
    return url != null
            && ProductRules.isHttpsUrl(url)
            && ProductRules.length(url) <= ProductRules.MAX_IMAGE_URL
        ? url
        : null;
  }

  private ProductDO ensureProduct(
      long shopId, String weidianItemId, String name, BigDecimal price, String imageUrl) {
    // Recheck under the same shop-item lock the import paths use: two copy jobs probing the same
    // source item would otherwise both insert it and one would fail on uk_crm_product_shop_item.
    products.lockShopItem(ProductRules.shopItemLockKey(shopId, weidianItemId));
    ProductDO existing =
        products.selectOne(
            new LambdaQueryWrapper<ProductDO>()
                .eq(ProductDO::getShopId, shopId)
                .eq(ProductDO::getWeidianItemId, weidianItemId)
                .last("LIMIT 1"));
    if (existing != null) {
      return existing;
    }
    if (name == null || name.isBlank() || price == null) {
      throw new BusinessException(
          com.tcrm.admin.shared.ErrorCode.WEIDIAN_API_FAILED,
          ProductLinkMessages.SOURCE_INCOMPLETE,
          null);
    }
    // A soft-deleted row keeps its immutable code: revive it instead of minting a new one, so a
    // converted link cannot re-grow the catalog with a duplicate listing under a fresh P-code.
    Long deletedId = products.findDeletedShopItemId(shopId, weidianItemId);
    if (deletedId != null) {
      products.reviveDeletedShopItem(deletedId, name, price, imageUrl, Instant.now());
      return products.selectById(deletedId);
    }
    Instant now = Instant.now();
    ProductDO product = new ProductDO();
    product.setProductCode(codes.next());
    product.setShopId(shopId);
    product.setWeidianItemId(weidianItemId);
    product.setName(name);
    product.setImageUrl(imageUrl);
    product.setPrice(price);
    product.setPriceCurrency("CNY");
    product.setStatus(1);
    product.setCreateTime(now);
    product.setUpdateTime(now);
    product.setDeleted(false);
    products.insert(product);
    return products.selectById(product.getId());
  }

  private void markSuccess(long itemId, String targetItemId, String warning, Long sourceShopId) {
    LambdaUpdateWrapper<CopyJobItemDO> update =
        new LambdaUpdateWrapper<CopyJobItemDO>()
            .eq(CopyJobItemDO::getId, itemId)
            .eq(CopyJobItemDO::getStatus, CopyJobItemDO.STATUS_PENDING)
            .set(CopyJobItemDO::getStatus, CopyJobItemDO.STATUS_SUCCESS)
            .set(CopyJobItemDO::getTargetItemId, targetItemId)
            .set(CopyJobItemDO::getErrorMessage, warning)
            .set(CopyJobItemDO::getUpdateTime, Instant.now());
    if (sourceShopId != null) {
      update.set(CopyJobItemDO::getSourceShopId, sourceShopId);
    }
    items.update(null, update);
  }

  /**
   * The KOL already owns this item or an existing copy of the same product: skip without a copy.
   */
  private void markSkipped(long itemId, String targetItemId, Long sourceShopId) {
    LambdaUpdateWrapper<CopyJobItemDO> update =
        new LambdaUpdateWrapper<CopyJobItemDO>()
            .eq(CopyJobItemDO::getId, itemId)
            .eq(CopyJobItemDO::getStatus, CopyJobItemDO.STATUS_PENDING)
            .set(CopyJobItemDO::getStatus, CopyJobItemDO.STATUS_SKIPPED)
            .set(CopyJobItemDO::getTargetItemId, targetItemId)
            .set(CopyJobItemDO::getUpdateTime, Instant.now());
    if (sourceShopId != null) {
      update.set(CopyJobItemDO::getSourceShopId, sourceShopId);
    }
    items.update(null, update);
  }

  private void markFailed(long itemId, String message, Long sourceShopId) {
    String safe =
        message == null
            ? ProductLinkMessages.WEIDIAN_FAILED
            : message.length() > 500 ? message.substring(0, 500) : message;
    LambdaUpdateWrapper<CopyJobItemDO> update =
        new LambdaUpdateWrapper<CopyJobItemDO>()
            .eq(CopyJobItemDO::getId, itemId)
            .in(
                CopyJobItemDO::getStatus,
                List.of(CopyJobItemDO.STATUS_PENDING, CopyJobItemDO.STATUS_FAILED))
            .set(CopyJobItemDO::getStatus, CopyJobItemDO.STATUS_FAILED)
            .set(CopyJobItemDO::getErrorMessage, safe)
            .set(CopyJobItemDO::getUpdateTime, Instant.now());
    if (sourceShopId != null) {
      update.set(CopyJobItemDO::getSourceShopId, sourceShopId);
    }
    items.update(null, update);
  }

  private static String failMessage(RuntimeException e) {
    if (e instanceof BusinessException be) {
      if (be.hasCustomMessage()) {
        return be.getMessage();
      }
      return ProductLinkMessages.zh(be.getErrorCode());
    }
    String msg = e.getMessage();
    if (msg == null || msg.isBlank()) {
      return ProductLinkMessages.WEIDIAN_FAILED;
    }
    if (msg.toLowerCase().contains("token") || msg.toLowerCase().contains("secret")) {
      return ProductLinkMessages.WEIDIAN_FAILED;
    }
    return msg.length() > 200
        ? ProductLinkMessages.WEIDIAN_FAILED + "：" + msg.substring(0, 180)
        : msg;
  }

  private static ThreadFactory namedThreads() {
    AtomicInteger sequence = new AtomicInteger();
    return work -> {
      Thread thread = new Thread(work, "copy-job-" + sequence.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  /** Carries a Weidian item id out of a rolled-back TX so the outer catch can record it. */
  static final class MappingPersistException extends RuntimeException {
    private final String weidianItemId;

    MappingPersistException(String weidianItemId, Throwable cause) {
      super(cause);
      this.weidianItemId = weidianItemId;
    }

    String weidianItemId() {
      return weidianItemId;
    }
  }

  private record ProbeHit(ShopDO shop, WeidianItemCopyApi.ProbedItem item) {}

  private record SourceLookup(ProductDO product, boolean conflict, boolean incomplete) {
    static SourceLookup missing() {
      return new SourceLookup(null, false, false);
    }

    static SourceLookup conflicted() {
      return new SourceLookup(null, true, false);
    }

    static SourceLookup lackingInfo() {
      return new SourceLookup(null, false, true);
    }

    static SourceLookup found(ProductDO product) {
      return new SourceLookup(product, false, false);
    }
  }
}
