package com.tcrm.admin.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.tcrm.admin.kol.api.KolApi;
import com.tcrm.admin.kol.api.KolRefDTO;
import com.tcrm.admin.product.mapper.ProductMapper;
import com.tcrm.admin.product.mapper.ProductSkuMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskItemMapper;
import com.tcrm.admin.product.mapper.ProductSyncTaskMapper;
import com.tcrm.admin.product.mapper.ShopMapper;
import com.tcrm.admin.product.model.ProductDO;
import com.tcrm.admin.product.model.ProductSkuDO;
import com.tcrm.admin.product.model.ProductSyncTaskDO;
import com.tcrm.admin.product.model.ProductSyncTaskItemDO;
import com.tcrm.admin.product.model.ShopDO;
import com.tcrm.admin.product.model.SyncHistoryRow;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.PageResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Read side of the source-product sync (design §6.2): task history, task detail with the conflict
 * comparison, and task details. Tasks and details are scoped to the current company by the tenant
 * interceptor, so another company's task id is simply not found (404).
 */
@Service
public class ProductSyncQueryService {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final TypeReference<List<ProductSkuDTO.AttrValue>> ATTR_VALUES =
      new TypeReference<>() {};

  private final ProductSyncTaskMapper tasks;
  private final ProductSyncTaskItemMapper items;
  private final ProductMapper products;
  private final ProductSkuMapper skus;
  private final ShopMapper shops;
  private final KolApi kols;

  public ProductSyncQueryService(
      ProductSyncTaskMapper tasks,
      ProductSyncTaskItemMapper items,
      ProductMapper products,
      ProductSkuMapper skus,
      ShopMapper shops,
      KolApi kols) {
    this.tasks = tasks;
    this.items = items;
    this.products = products;
    this.skus = skus;
    this.shops = shops;
    this.kols = kols;
  }

  public PageResult<SyncHistoryRow> history(
      int page, int size, String parent, String child, String source, String field) {
    var paging = new Page<SyncHistoryRow>(page, size);
    paging.setOptimizeCountSql(false);
    var result = tasks.history(paging, parent, child, source, field);
    return new PageResult<>(result.getRecords(), result.getTotal(), page, size);
  }

  /** Task history of one source product, newest first. */
  public PageResult<SyncTaskView> tasks(Long productId, int page, int size) {
    if (products.selectById(productId) == null) {
      throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
    }
    var result =
        tasks.selectPage(
            new Page<>(page, size),
            new LambdaQueryWrapper<ProductSyncTaskDO>()
                .eq(ProductSyncTaskDO::getProductId, productId)
                .orderByDesc(ProductSyncTaskDO::getCreateTime)
                .orderByDesc(ProductSyncTaskDO::getId));
    return new PageResult<>(
        result.getRecords().stream().map(ProductSyncQueryService::view).toList(),
        result.getTotal(),
        page,
        size);
  }

  public PageResult<SyncTaskView> childTasks(Long productId, int page, int size) {
    var history = tasks(productId, page, size);
    if (history.items().isEmpty()) {
      return history;
    }
    var counts =
        items.countCopies(history.items().stream().map(SyncTaskView::id).toList()).stream()
            .collect(
                java.util.stream.Collectors.toMap(
                    ProductSyncTaskItemMapper.CopyCounts::taskId, count -> count));
    return history.map(
        task -> {
          var count =
              counts.getOrDefault(
                  task.id(), new ProductSyncTaskItemMapper.CopyCounts(task.id(), 0, 0, 0, 0));
          return new SyncTaskView(
              task.id(),
              task.productId(),
              task.triggerType(),
              task.basedOnRevision(),
              task.status(),
              count.total(),
              count.success(),
              count.failed(),
              count.skipped(),
              task.createTime(),
              task.startedAt(),
              task.finishedAt(),
              task.errorMessage());
        });
  }

  public PageResult<ProductUpdateView> updates(Long productId, int page, int size) {
    if (products.selectById(productId) == null) {
      throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
    }
    var result = tasks.updates(new Page<>(page, size), productId);
    return new PageResult<>(
        result.getRecords().stream()
            .map(
                row ->
                    new ProductUpdateView(
                        row.revision(),
                        row.origin(),
                        List.of(row.changedFields().split(",")),
                        row.updateTime()))
            .toList(),
        result.getTotal(),
        page,
        size);
  }

  /** One source-product update row without exposing the mapper record to controllers. */
  public record ProductUpdateView(
      Long revision, String origin, List<String> changedFields, Instant updateTime) {}

  public JsonNode changeValues(Long productId, Long revision) {
    if (products.selectById(productId) == null) {
      throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
    }
    String values = tasks.changeValues(productId, revision);
    return values == null ? null : JSON.readTree(values);
  }

  /** Task detail; a conflict task carries the system/Weidian comparison. */
  public SyncTaskView.Detail task(Long taskId) {
    ProductSyncTaskDO task = require(taskId);
    return new SyncTaskView.Detail(view(task), conflict(task));
  }

  /** Details of one task, optionally filtered by status, source first. */
  public PageResult<SyncTaskItemView> items(Long taskId, String status, int page, int size) {
    return items(taskId, status, null, null, page, size);
  }

  public PageResult<SyncTaskItemView> items(
      Long taskId, String status, String targetType, String itemId, int page, int size) {
    require(taskId);
    var result =
        items.selectPage(
            new Page<>(page, size),
            new LambdaQueryWrapper<ProductSyncTaskItemDO>()
                .eq(ProductSyncTaskItemDO::getTaskId, taskId)
                .eq(status != null, ProductSyncTaskItemDO::getStatus, status)
                .like(itemId != null, ProductSyncTaskItemDO::getWeidianItemId, itemId)
                .eq(targetType != null, ProductSyncTaskItemDO::getTargetType, targetType)
                .orderByAsc(ProductSyncTaskItemDO::getId));
    List<ProductSyncTaskItemDO> rows = result.getRecords();
    Map<Long, KolRefDTO> creators = creators(rows);
    Map<Long, ShopDO> shopRows = shops(rows);
    return new PageResult<>(
        rows.stream().map(row -> item(row, creators, shopRows)).toList(),
        result.getTotal(),
        page,
        size);
  }

  private ProductSyncTaskDO require(Long taskId) {
    ProductSyncTaskDO task = tasks.selectById(taskId);
    if (task == null) {
      throw new BusinessException(ErrorCode.COMMON_NOT_FOUND);
    }
    return task;
  }

  private static SyncTaskView view(ProductSyncTaskDO task) {
    return new SyncTaskView(
        task.getId(),
        task.getProductId(),
        task.getTriggerType(),
        task.getBasedOnRevision(),
        task.getStatus(),
        value(task.getTotalCount()),
        value(task.getSuccessCount()),
        value(task.getFailCount()),
        value(task.getSkipCount()),
        task.getCreateTime(),
        task.getStartedAt(),
        task.getFinishedAt(),
        task.getErrorMessage());
  }

  private static int value(Integer number) {
    return number == null ? 0 : number;
  }

  /**
   * The comparison of design §6.2: system values from the product and its model rows, Weidian
   * values from the source detail's {@code remote_snapshot} stored when the conflict was detected.
   */
  private SyncTaskView.Conflict conflict(ProductSyncTaskDO task) {
    if (!ProductSyncTasks.TASK_CONFLICT.equals(task.getStatus())) {
      return null;
    }
    ProductDO product = products.selectById(task.getProductId());
    if (product == null) {
      return null;
    }
    ProductSyncTaskItemDO source =
        items.listByTask(task.getId()).stream()
            .filter(row -> ProductSyncTasks.SOURCE.equals(row.getTargetType()))
            .findFirst()
            .orElse(null);
    if (source == null || source.getRemoteSnapshot() == null) {
      return null;
    }
    return new SyncTaskView.Conflict(systemSide(product), weidianSide(source.getRemoteSnapshot()));
  }

  private SyncTaskView.Side systemSide(ProductDO product) {
    return new SyncTaskView.Side(
        product.getName(),
        ProductSyncSnapshots.images(product),
        ProductRules.priceText(product.getPrice()),
        product.getStock(),
        product.getStatus(),
        skus
            .selectList(
                new LambdaQueryWrapper<ProductSkuDO>()
                    .eq(ProductSkuDO::getProductId, product.getId())
                    .orderByAsc(ProductSkuDO::getSort, ProductSkuDO::getId))
            .stream()
            .map(
                row ->
                    new SyncTaskView.Sku(
                        attrValues(row.getAttrValues()),
                        ProductRules.priceText(row.getPrice()),
                        row.getStock()))
            .toList());
  }

  private static SyncTaskView.Side weidianSide(String snapshot) {
    JsonNode node = JSON.readTree(snapshot);
    List<String> images = new ArrayList<>();
    if (node.path("images").isArray()) {
      node.path("images").forEach(image -> images.add(image.asText()));
    }
    List<SyncTaskView.Sku> skus = new ArrayList<>();
    if (node.path("skus").isArray()) {
      for (JsonNode sku : node.path("skus")) {
        skus.add(
            new SyncTaskView.Sku(
                attrValues(sku.path("attrValues")),
                sku.path("price").isNull() ? null : sku.path("price").asText(),
                sku.path("stock").isNull() ? null : sku.path("stock").asInt()));
      }
    }
    return new SyncTaskView.Side(
        node.path("name").isNull() ? null : node.path("name").asText(),
        images,
        node.path("price").isNull() ? null : node.path("price").asText(),
        node.path("stock").isNull() ? null : node.path("stock").asInt(),
        node.path("status").isNull() ? null : node.path("status").asInt(),
        skus);
  }

  private static List<ProductSkuDTO.AttrValue> attrValues(String json) {
    if (json == null || json.isBlank()) {
      return List.of();
    }
    return JSON.readValue(json, ATTR_VALUES);
  }

  private static List<ProductSkuDTO.AttrValue> attrValues(JsonNode node) {
    if (!node.isArray()) {
      return List.of();
    }
    return JSON.readValue(node.toString(), ATTR_VALUES);
  }

  private Map<Long, KolRefDTO> creators(List<ProductSyncTaskItemDO> rows) {
    Set<Long> wanted = new HashSet<>();
    rows.stream()
        .map(ProductSyncTaskItemDO::getKolId)
        .filter(id -> id != null)
        .forEach(wanted::add);
    Map<Long, KolRefDTO> codes = new HashMap<>();
    if (wanted.isEmpty()) {
      return codes;
    }
    for (KolRefDTO kol : kols.listByIds(wanted)) {
      codes.put(kol.id(), kol);
    }
    return codes;
  }

  private Map<Long, ShopDO> shops(List<ProductSyncTaskItemDO> rows) {
    Set<Long> wanted = new HashSet<>();
    rows.stream()
        .map(ProductSyncTaskItemDO::getShopId)
        .filter(id -> id != null)
        .forEach(wanted::add);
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

  private static SyncTaskItemView item(
      ProductSyncTaskItemDO row, Map<Long, KolRefDTO> creators, Map<Long, ShopDO> shops) {
    ShopDO shop = shops.get(row.getShopId());
    KolRefDTO creator = creators.get(row.getKolId());
    return new SyncTaskItemView(
        row.getId(),
        row.getTargetType(),
        row.getKolId(),
        creator == null ? null : creator.kolCode(),
        creator == null ? null : creator.name(),
        row.getShopId(),
        shop == null ? null : shop.getShopName(),
        row.getWeidianItemId(),
        row.getStatus(),
        value(row.getAttempts()),
        row.getErrorMessage(),
        row.getRemark(),
        row.getStartedAt(),
        row.getFinishedAt());
  }
}
