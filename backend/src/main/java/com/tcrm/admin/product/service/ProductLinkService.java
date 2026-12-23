package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tcrm.admin.kol.api.CopyTargetShopApi;
import com.tcrm.admin.kol.api.CopyTokenApi;
import com.tcrm.admin.kol.api.CopyTokenGrantDTO;
import com.tcrm.admin.product.api.WeidianItemCopyApi;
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
import com.tcrm.admin.shared.api.SystemConfigApi;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * External product-link APIs for the customer spreadsheet script (task 17b / ADR-019). Controllers
 * stay thin; company scope is opened from the token or job after a system-scope lookup.
 */
@Service
public class ProductLinkService {
  static final String CHANNEL_WEIDIAN = "WEIDIAN";
  static final String TCR_TEMPLATE_CODE = "TCRM_RELAY";

  /** Per-request item limit for {@code /convert}, editable in system configuration (task 138). */
  static final String MAX_CONVERT_ITEMS_KEY = "product-links.max-convert-items";

  static final int DEFAULT_MAX_CONVERT_ITEMS = 500;
  static final int MAX_RESOLVE_ITEMS = 50;

  private final CopyTokenApi tokens;
  private final CopyTargetShopApi targetShops;
  private final CopyJobMapper jobs;
  private final CopyJobItemMapper items;
  private final ShopMapper shops;
  private final KolItemMapper kolItems;
  private final ProductLinkRateLimiter rates;
  private final CopyJobWorker worker;
  private final CopyJobProgress progress;
  private final WeidianItemCopyApi copies;
  private final JdbcTemplate jdbc;
  private final ProductMapper products;
  private final CopyJobFailureRecorder failures;
  private final SecureRandom random;
  private final SystemConfigApi configs;
  private final CopyDailyQuota dailyQuota;

  @Autowired
  public ProductLinkService(
      CopyTokenApi tokens,
      CopyTargetShopApi targetShops,
      CopyJobMapper jobs,
      CopyJobItemMapper items,
      ShopMapper shops,
      KolItemMapper kolItems,
      ProductLinkRateLimiter rates,
      CopyJobWorker worker,
      CopyJobProgress progress,
      WeidianItemCopyApi copies,
      JdbcTemplate jdbc,
      ProductMapper products,
      CopyJobFailureRecorder failures,
      SystemConfigApi configs,
      CopyDailyQuota dailyQuota) {
    this.tokens = tokens;
    this.targetShops = targetShops;
    this.jobs = jobs;
    this.items = items;
    this.shops = shops;
    this.kolItems = kolItems;
    this.rates = rates;
    this.worker = worker;
    this.progress = progress;
    this.copies = copies;
    this.jdbc = jdbc;
    this.products = products;
    this.failures = failures;
    this.configs = configs;
    this.dailyQuota = dailyQuota;
    this.random = new SecureRandom();
  }

  ProductLinkService(
      CopyTokenApi tokens,
      CopyTargetShopApi targetShops,
      CopyJobMapper jobs,
      CopyJobItemMapper items,
      ShopMapper shops,
      KolItemMapper kolItems,
      ProductLinkRateLimiter rates,
      CopyJobWorker worker,
      CopyJobProgress progress,
      WeidianItemCopyApi copies,
      JdbcTemplate jdbc,
      ProductMapper products,
      CopyJobFailureRecorder failures,
      String linkBaseUrl,
      SecureRandom random) {
    this.tokens = tokens;
    this.targetShops = targetShops;
    this.jobs = jobs;
    this.items = items;
    this.shops = shops;
    this.kolItems = kolItems;
    this.rates = rates;
    this.worker = worker;
    this.progress = progress;
    this.copies = copies;
    this.jdbc = jdbc;
    this.products = products;
    this.failures = failures;
    this.configs =
        new SystemConfigApi() {
          @Override
          public String getValue(String key) {
            return linkBaseUrl == null ? "" : linkBaseUrl.replaceAll("/+$", "");
          }

          @Override
          public int getInt(String key) {
            return MAX_CONVERT_ITEMS_KEY.equals(key) ? DEFAULT_MAX_CONVERT_ITEMS : 0;
          }
        };
    this.dailyQuota = null;
    this.random = random;
  }

  ProductLinkService(
      CopyTokenApi tokens,
      CopyJobMapper jobs,
      CopyJobItemMapper items,
      ShopMapper shops,
      KolItemMapper kolItems,
      ProductLinkRateLimiter rates,
      CopyJobWorker worker,
      CopyJobProgress progress,
      WeidianItemCopyApi copies,
      JdbcTemplate jdbc,
      String linkBaseUrl,
      SecureRandom random) {
    this(
        tokens,
        null,
        jobs,
        items,
        shops,
        kolItems,
        rates,
        worker,
        progress,
        copies,
        jdbc,
        null,
        null,
        linkBaseUrl,
        random);
  }

  public List<LinkTemplateView> templates(String channelCode) {
    String channel =
        channelCode == null || channelCode.isBlank()
            ? CHANNEL_WEIDIAN
            : channelCode.strip().toUpperCase(Locale.ROOT);
    List<LinkTemplateView> out = new ArrayList<>();
    // The SparkTrack relay template is temporarily disabled: the customer does not need relay
    // links for now (owner decision 2026-11-07). Restore this block to bring it back. The dedupe
    // set below still holds the relay URL, so a company template with the same URL is not listed
    // as if it were a separate platform.
    // out.add(
    //     new LinkTemplateView(
    //         "tcrm-relay",
    //         TCR_TEMPLATE_CODE,
    //         "SparkTrack 中转",
    //         configs.getValue("url.link") + "/i/{PRODUCT_ID}",
    //         channel,
    //         0));
    // Merge enabled company templates, dedupe by template_url (system scope: public platform URLs).
    List<LinkTemplateView> platforms =
        TenantScope.callSystem(
            "list public link templates for product-link scripts",
            () ->
                jdbc.query(
                    """
                    SELECT id, template_code, template_name, template_url, channel_code, sort_order
                    FROM crm_link_template
                    WHERE is_deleted = FALSE AND status = 1
                      AND (CAST(? AS VARCHAR) IS NULL OR channel_code = ?)
                    ORDER BY sort_order ASC, id ASC
                    """,
                    (rs, i) ->
                        new LinkTemplateView(
                            Long.toString(rs.getLong("id")),
                            rs.getString("template_code"),
                            rs.getString("template_name"),
                            rs.getString("template_url"),
                            rs.getString("channel_code"),
                            rs.getInt("sort_order")),
                    channel,
                    channel));
    Set<String> seenUrls = new HashSet<>();
    seenUrls.add(configs.getValue("url.link") + "/i/{PRODUCT_ID}");
    for (LinkTemplateView row : platforms) {
      if (row.templateUrl() == null || !seenUrls.add(row.templateUrl())) {
        continue;
      }
      out.add(row);
    }
    return out;
  }

  @Transactional(rollbackFor = Exception.class)
  public ConvertResult convert(ConvertCommand command) {
    if (command.items() == null || command.items().isEmpty()) {
      throw ProductLinkMessages.chinese(ErrorCode.COMMON_VALIDATION_FAILED);
    }
    int maxItems = configs.getInt(MAX_CONVERT_ITEMS_KEY);
    if (command.items().size() > maxItems) {
      throw new BusinessException(
          ErrorCode.COMMON_VALIDATION_FAILED, ProductLinkMessages.tooManyItems(maxItems), null);
    }
    CopyTokenGrantDTO grant = authenticate(command.token());
    rates.checkConvertToken(grant.tokenId());
    return TenantScope.callCompany(
        grant.tenantId(),
        () -> {
          // Deduplicate by sourceProductId within the job (first wins).
          Map<String, ConvertItem> unique = new LinkedHashMap<>();
          for (ConvertItem item : command.items()) {
            if (item == null || blank(item.sourceProductId())) {
              continue;
            }
            String id = item.sourceProductId().strip();
            if (!id.matches("^[0-9]{1,32}$")) {
              continue;
            }
            unique.putIfAbsent(id, item);
          }
          if (unique.isEmpty()) {
            throw ProductLinkMessages.chinese(ErrorCode.COMMON_VALIDATION_FAILED);
          }
          if (dailyQuota != null) {
            // Task 140: refuse before any task row when today's add-item allowance is short.
            dailyQuota.requireRoom(grant.tenantId(), unique.size());
          }
          long targetShopId = resolveTargetShop(grant, command, unique.size());
          Instant now = Instant.now();
          String jobCode = newJobCode();
          CopyJobDO job = new CopyJobDO();
          job.setTenantId(grant.tenantId());
          job.setKolId(grant.kolId());
          job.setTokenId(grant.tokenId());
          job.setJobCode(jobCode);
          job.setCallerPlatform(
              blank(command.callerPlatform()) ? "unknown" : command.callerPlatform().strip());
          job.setTargetShopId(targetShopId);
          job.setTargetChannel(channelOf(grant.targetChannel()));
          job.setStatus(CopyJobDO.STATUS_PROCESSING);
          job.setTotalCount(unique.size());
          job.setSuccessCount(0);
          job.setFailCount(0);
          job.setCreateTime(now);
          job.setUpdateTime(now);
          jobs.insert(job);
          for (ConvertItem item : unique.values()) {
            CopyJobItemDO row = new CopyJobItemDO();
            row.setJobId(job.getId());
            row.setTenantId(grant.tenantId());
            String channel =
                blank(item.sourceChannelCode())
                    ? CHANNEL_WEIDIAN
                    : item.sourceChannelCode().strip().toUpperCase(Locale.ROOT);
            row.setSourceChannel(channel);
            row.setSourceProductId(item.sourceProductId().strip());
            if (CHANNEL_WEIDIAN.equals(channel)) {
              row.setSourceShopId(uniqueSourceShop(item.sourceProductId().strip()));
            }
            row.setRuleId(blank(item.ruleId()) ? null : item.ruleId().strip());
            if (!CHANNEL_WEIDIAN.equals(channel)) {
              row.setStatus(CopyJobItemDO.STATUS_FAILED);
              row.setErrorMessage(ProductLinkMessages.UNSUPPORTED_CHANNEL);
            } else {
              row.setStatus(CopyJobItemDO.STATUS_PENDING);
            }
            row.setUpdateTime(now);
            items.insert(row);
          }
          progress.recountAndMaybeFinish(job.getId());
          submitAfterCommit(job.getId());
          return new ConvertResult(jobCode);
        });
  }

  /**
   * The worker reads the job on another connection, so it must start only after this transaction
   * commits; started earlier it finds no row and the job stays processing (task 131).
   */
  private void submitAfterCommit(long jobId) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      worker.submit(jobId);
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            worker.submit(jobId);
          }
        });
  }

  public ResolveResult resolve(String jobCode, ResolveCommand command) {
    if (command.items() == null || command.items().isEmpty()) {
      throw ProductLinkMessages.chinese(ErrorCode.COMMON_VALIDATION_FAILED);
    }
    if (command.items().size() > MAX_RESOLVE_ITEMS) {
      throw ProductLinkMessages.chinese(ErrorCode.COMMON_VALIDATION_FAILED);
    }
    CopyTokenGrantDTO grant = authenticate(command.token());
    rates.checkResolveToken(grant.tokenId());
    CopyJobDO job =
        TenantScope.callSystem(
            "locate copy job by code for items/resolve", () -> requireJob(jobCode));
    if (job.getKolId() != grant.kolId() || job.getTenantId() != grant.tenantId()) {
      throw ProductLinkMessages.chinese(ErrorCode.COPY_TOKEN_INVALID);
    }
    return TenantScope.callCompany(job.getTenantId(), () -> buildResolve(job, command.items()));
  }

  public JobView getJob(String jobCode) {
    CopyJobDO job = TenantScope.callSystem("locate copy job by code", () -> requireJob(jobCode));
    return TenantScope.callCompany(
        job.getTenantId(),
        () ->
            new JobView(
                job.getJobCode(),
                job.getStatus(),
                job.getTotalCount() == null ? 0 : job.getTotalCount(),
                job.getSuccessCount() == null ? 0 : job.getSuccessCount(),
                job.getFailCount() == null ? 0 : job.getFailCount()));
  }

  public List<JobItemView> listItems(String jobCode) {
    CopyJobDO job =
        TenantScope.callSystem("locate copy job by code for items", () -> requireJob(jobCode));
    return TenantScope.callCompany(
        job.getTenantId(),
        () -> {
          ShopDO target = shops.selectById(job.getTargetShopId());
          String storeId = target == null ? "" : Objects.toString(target.getWeidianShopId(), "");
          List<JobItemView> out = new ArrayList<>();
          for (CopyJobItemDO row : items.listByJob(job.getId())) {
            out.add(toJobItemView(row, storeId));
          }
          return out;
        });
  }

  private ResolveResult buildResolve(CopyJobDO job, List<ResolveItem> requested) {
    ShopDO target = shops.selectById(job.getTargetShopId());
    String storeId = target == null ? "" : Objects.toString(target.getWeidianShopId(), "");
    Map<String, CopyJobItemDO> bySource = new HashMap<>();
    for (CopyJobItemDO row : items.listByJob(job.getId())) {
      bySource.put(key(row.getSourceChannel(), row.getSourceProductId()), row);
    }
    boolean pending = false;
    List<ResolveItemView> views = new ArrayList<>();
    for (ResolveItem req : requested) {
      String channel =
          blank(req.sourceChannelCode())
              ? CHANNEL_WEIDIAN
              : req.sourceChannelCode().strip().toUpperCase(Locale.ROOT);
      String productId = req.sourceProductId() == null ? "" : req.sourceProductId().strip();
      CopyJobItemDO row = bySource.get(key(channel, productId));
      if (row == null) {
        // already_applied: source id is already this KOL's exclusive item id
        if (CHANNEL_WEIDIAN.equals(channel) && productId.matches("^[0-9]{1,32}$")) {
          KolItemDO existing =
              kolItems.selectOne(
                  new LambdaQueryWrapper<KolItemDO>()
                      .eq(KolItemDO::getKolId, job.getKolId())
                      .eq(KolItemDO::getWeidianItemId, productId)
                      .isNull(KolItemDO::getValidTo)
                      .last("LIMIT 1"));
          if (existing != null) {
            views.add(
                new ResolveItemView(channel, productId, "already_applied", null, null, null, null));
            continue;
          }
        }
        views.add(new ResolveItemView(channel, productId, "not_found", null, null, null, null));
        continue;
      }
      if (CopyJobItemDO.STATUS_PENDING.equals(row.getStatus())) {
        pending = true;
        views.add(new ResolveItemView(channel, productId, "pending", null, null, null, null));
        continue;
      }
      if (CopyJobItemDO.STATUS_SUCCESS.equals(row.getStatus())
          || CopyJobItemDO.STATUS_SKIPPED.equals(row.getStatus())) {
        // skipped rows already own the copy: the external contract only knows success (ADR-019).
        views.add(
            new ResolveItemView(
                channel,
                productId,
                "success",
                CHANNEL_WEIDIAN,
                row.getTargetItemId(),
                storeId,
                null));
        continue;
      }
      // failed — conflict uses a dedicated resolve status when the message matches
      String status =
          ProductLinkMessages.SOURCE_CONFLICT.equals(row.getErrorMessage()) ? "conflict" : "failed";
      views.add(
          new ResolveItemView(channel, productId, status, null, null, null, row.getErrorMessage()));
    }
    // Script accepts ready / preparing / job_pending; we never emit preparing.
    String status = pending ? "job_pending" : "ready";
    // When still processing overall, also job_pending even if this batch has no pending rows yet.
    if (!pending && CopyJobDO.STATUS_PROCESSING.equals(job.getStatus())) {
      status = "job_pending";
    }
    String resultVersion =
        job.getUpdateTime() == null
            ? Long.toString(Instant.now().toEpochMilli())
            : Long.toString(job.getUpdateTime().toEpochMilli());
    // ready requires non-empty resultVersion string (script check).
    return new ResolveResult(job.getJobCode(), status, resultVersion, views);
  }

  private JobItemView toJobItemView(CopyJobItemDO row, String storeId) {
    // skipped rows already own the copy: the external contract only knows success (ADR-019).
    String status =
        CopyJobItemDO.STATUS_SKIPPED.equals(row.getStatus())
            ? CopyJobItemDO.STATUS_SUCCESS
            : row.getStatus();
    boolean resolved = CopyJobItemDO.STATUS_SUCCESS.equals(status);
    return new JobItemView(
        row.getSourceChannel(),
        row.getSourceProductId(),
        status,
        resolved ? CHANNEL_WEIDIAN : null,
        row.getTargetItemId(),
        resolved ? storeId : null,
        row.getErrorMessage());
  }

  private CopyTokenGrantDTO authenticate(String token) {
    if (blank(token)) {
      throw ProductLinkMessages.chinese(ErrorCode.COPY_TOKEN_INVALID);
    }
    try {
      return tokens.authenticate(token.strip());
    } catch (BusinessException e) {
      throw ProductLinkMessages.wrap(e);
    }
  }

  private long resolveTargetShop(CopyTokenGrantDTO grant, ConvertCommand command, int quantity) {
    Long shopId = grant.targetShopId();
    if (targetShops == null) {
      if (shopId == null) {
        throw ProductLinkMessages.chinese(ErrorCode.COPY_TARGET_SHOP_MISSING);
      }
      return assertReadyOrRecord(grant, command, shopId);
    }
    if (shopId == null) {
      try {
        shopId =
            TenantScope.callCompany(
                grant.tenantId(),
                () -> targetShops.allocateCopyTarget(grant.targetChannel(), quantity));
      } catch (BusinessException e) {
        // Capacity / pool miss happens before a target shop is fixed — do not create a job.
        throw ProductLinkMessages.wrap(e);
      }
    } else {
      Long selectedShopId = shopId;
      try {
        TenantScope.runCompany(
            grant.tenantId(),
            () -> targetShops.validateCopyTarget(selectedShopId, grant.targetChannel(), quantity));
      } catch (BusinessException e) {
        // Named-shop capacity / eligibility failures stay without a task row (task 37).
        throw ProductLinkMessages.wrap(e);
      }
    }
    return assertReadyOrRecord(grant, command, shopId);
  }

  /** Shop is chosen; unauthorized / disabled / missing still leave a failed task for admins. */
  private long assertReadyOrRecord(CopyTokenGrantDTO grant, ConvertCommand command, long shopId) {
    try {
      ShopDO shop = shops.selectById(shopId);
      if (shop == null) {
        throw ProductLinkMessages.chinese(ErrorCode.COPY_TARGET_SHOP_MISSING);
      }
      if (shop.getStatus() == null || shop.getStatus() != 1) {
        throw ProductLinkMessages.chinese(ErrorCode.SHOP_DISABLED);
      }
      if (!copies.isShopAuthorized(shopId)) {
        throw ProductLinkMessages.chinese(ErrorCode.WEIDIAN_SHOP_NOT_AUTHORIZED);
      }
      return shopId;
    } catch (BusinessException ex) {
      if (failures != null) {
        failures.record(failedJob(grant, command, shopId, ex));
      }
      throw ex;
    }
  }

  /**
   * One source-shop product for this item id. Any other shop, or more than one source shop, stays
   * empty.
   */
  private Long uniqueSourceShop(String weidianItemId) {
    List<ProductDO> found =
        products.selectList(
            new LambdaQueryWrapper<ProductDO>().eq(ProductDO::getWeidianItemId, weidianItemId));
    if (found == null || found.isEmpty()) {
      return null;
    }
    Set<Long> shopIds = new HashSet<>();
    for (ProductDO product : found) {
      if (product.getShopId() != null) {
        shopIds.add(product.getShopId());
      }
    }
    if (shopIds.isEmpty()) {
      return null;
    }
    List<ShopDO> rows =
        shops.selectList(new LambdaQueryWrapper<ShopDO>().in(ShopDO::getId, shopIds));
    Set<Long> sources = new HashSet<>();
    for (ShopDO shop : rows) {
      if (Boolean.TRUE.equals(shop.getSource())) {
        sources.add(shop.getId());
      }
    }
    if (sources.size() != 1) {
      return null;
    }
    return sources.iterator().next();
  }

  private CopyJobDO failedJob(
      CopyTokenGrantDTO grant, ConvertCommand command, long shopId, BusinessException error) {
    Instant now = Instant.now();
    CopyJobDO job = new CopyJobDO();
    job.setTenantId(grant.tenantId());
    job.setKolId(grant.kolId());
    job.setTokenId(grant.tokenId());
    job.setJobCode(newJobCode());
    job.setCallerPlatform(
        blank(command.callerPlatform()) ? "unknown" : command.callerPlatform().strip());
    job.setTargetShopId(shopId);
    job.setTargetChannel(channelOf(grant.targetChannel()));
    job.setStatus(CopyJobDO.STATUS_FAILED);
    job.setTotalCount(0);
    job.setSuccessCount(0);
    job.setFailCount(0);
    job.setErrorMessage(taskError(grant, error));
    job.setCreateTime(now);
    job.setUpdateTime(now);
    job.setFinishTime(now);
    return job;
  }

  private static String channelOf(String channel) {
    return blank(channel) ? CHANNEL_WEIDIAN : channel.strip().toUpperCase(Locale.ROOT);
  }

  private static String taskError(CopyTokenGrantDTO grant, BusinessException error) {
    // The script still receives the original exception. A named shop that is not in the
    // database shares that exception with "no default shop", which would misstate this row.
    if (error.getErrorCode() == ErrorCode.COPY_TARGET_SHOP_MISSING
        && grant.targetShopId() != null) {
      return ProductLinkMessages.TARGET_NOT_FOUND;
    }
    String message = error.getMessage();
    if (blank(message)) {
      message = ProductLinkMessages.zh(error.getErrorCode());
    }
    String trimmed = message.strip();
    return trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
  }

  private CopyJobDO requireJob(String jobCode) {
    if (blank(jobCode)) {
      throw ProductLinkMessages.chinese(ErrorCode.COMMON_NOT_FOUND);
    }
    CopyJobDO job = jobs.findByCode(jobCode.strip());
    if (job == null) {
      throw ProductLinkMessages.chinese(ErrorCode.COMMON_NOT_FOUND);
    }
    return job;
  }

  private String newJobCode() {
    byte[] bytes = new byte[16];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static String key(String channel, String productId) {
    return (channel == null ? "" : channel) + ":" + (productId == null ? "" : productId);
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  public record LinkTemplateView(
      String id,
      String templateCode,
      String templateName,
      String templateUrl,
      String channelCode,
      int sortOrder) {}

  public record ConvertCommand(String token, String callerPlatform, List<ConvertItem> items) {}

  public record ConvertItem(String sourceChannelCode, String sourceProductId, String ruleId) {}

  public record ConvertResult(String jobCode) {}

  public record ResolveCommand(String token, List<ResolveItem> items) {}

  public record ResolveItem(String sourceChannelCode, String sourceProductId) {}

  public record ResolveResult(
      String jobCode, String status, String resultVersion, List<ResolveItemView> items) {}

  public record ResolveItemView(
      String sourceChannelCode,
      String sourceProductId,
      String status,
      String targetChannelCode,
      String targetExternalProductId,
      String targetStoreId,
      String errorMessage) {}

  public record JobView(
      String jobCode, String status, int totalCount, int successCount, int failCount) {}

  public record JobItemView(
      String sourceChannelCode,
      String sourceProductId,
      String status,
      String targetChannelCode,
      String targetExternalProductId,
      String targetStoreId,
      String errorMessage) {}
}
