package com.tcrm.admin.product.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.tcrm.admin.product.model.SyncHistoryRow;
import com.tcrm.admin.product.service.ProductSyncQueryService;
import com.tcrm.admin.product.service.ProductSyncService;
import com.tcrm.admin.shared.AuditLog;
import com.tcrm.admin.shared.PageResult;
import com.tcrm.admin.shared.R;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Source-product sync (ADR-041 §6, §7; design §6.2): task history, task detail with the conflict
 * comparison, task details, retry, manual sync and the conflict decision. Reads need {@code
 * product:view}; every write needs {@code product:edit} and is audited.
 */
@RestController
@RequestMapping("/admin-api/product")
public class ProductSyncController {
  private final ProductSyncService sync;
  private final ProductSyncQueryService queries;

  public ProductSyncController(ProductSyncService sync, ProductSyncQueryService queries) {
    this.sync = sync;
    this.queries = queries;
  }

  @GetMapping("/products/{id}/update-logs/{revision}")
  @SaCheckPermission("product:view")
  public R<tools.jackson.databind.JsonNode> changeValues(
      @PathVariable @Min(1) Long id, @PathVariable @Min(0) Long revision) {
    return R.ok(queries.changeValues(id, revision));
  }

  @GetMapping("/sync-history")
  @SaCheckPermission("product:view")
  public R<PageResult<SyncHistoryRow>> history(
      @Valid @ModelAttribute SyncTaskPageQuery query,
      @RequestParam(required = false) String parent,
      @RequestParam(required = false) String child,
      @RequestParam(required = false) String source,
      @RequestParam(required = false) String field) {
    return R.ok(
        queries.history(
            query.pageOrDefault(), query.sizeOrDefault(), parent, child, source, field));
  }

  @GetMapping("/products/{id}/sync-tasks")
  @SaCheckPermission("product:view")
  public R<PageResult<SyncTaskVO>> tasks(
      @PathVariable @Min(1) Long id,
      @Valid @ModelAttribute SyncTaskPageQuery query,
      @RequestParam(defaultValue = "false") boolean childCounts) {
    var page =
        childCounts
            ? queries.childTasks(id, query.pageOrDefault(), query.sizeOrDefault())
            : queries.tasks(id, query.pageOrDefault(), query.sizeOrDefault());
    return R.ok(page.map(SyncTaskVO::from));
  }

  @GetMapping("/products/{id}/update-logs")
  @SaCheckPermission("product:view")
  public R<PageResult<UpdateLog>> updates(
      @PathVariable @Min(1) Long id, @Valid @ModelAttribute SyncTaskPageQuery query) {
    return R.ok(
        queries
            .updates(id, query.pageOrDefault(), query.sizeOrDefault())
            .map(
                row ->
                    new UpdateLog(
                        row.revision(),
                        row.origin(),
                        List.of(row.changedFields().split(",")),
                        row.updateTime())));
  }

  public record UpdateLog(
      Long revision, String origin, List<String> changedFields, Instant updateTime) {}

  @GetMapping("/sync-tasks/{taskId}")
  @SaCheckPermission("product:view")
  public R<SyncTaskDetailVO> task(@PathVariable @Min(1) Long taskId) {
    return R.ok(SyncTaskDetailVO.from(queries.task(taskId)));
  }

  @GetMapping("/sync-tasks/{taskId}/items")
  @SaCheckPermission("product:view")
  public R<PageResult<SyncTaskItemVO>> items(
      @PathVariable @Min(1) Long taskId, @Valid @ModelAttribute SyncTaskItemQuery query) {
    var page =
        query.targetType() == null && query.itemId() == null
            ? queries.items(
                taskId, query.statusFilter(), query.pageOrDefault(), query.sizeOrDefault())
            : queries.items(
                taskId,
                query.statusFilter(),
                query.targetType(),
                query.itemId(),
                query.pageOrDefault(),
                query.sizeOrDefault());
    return R.ok(page.map(SyncTaskItemVO::from));
  }

  @PostMapping("/sync-tasks/{taskId}/failed-copy-retries")
  @SaCheckPermission("product:edit")
  @AuditLog(module = "PRODUCT", action = "Retry failed product copies")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public R<Void> retryFailedCopies(@PathVariable @Min(1) Long taskId) {
    sync.retryFailedCopies(taskId);
    return R.ok(null);
  }

  @PostMapping("/sync-tasks/{taskId}/retries")
  @SaCheckPermission("product:edit")
  @AuditLog(module = "PRODUCT", action = "Retry product sync task")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public R<Void> retry(@PathVariable @Min(1) Long taskId) {
    sync.retry(taskId);
    return R.ok(null);
  }

  @PostMapping("/products/{id}/syncs")
  @SaCheckPermission("product:edit")
  @AuditLog(module = "PRODUCT", action = "Sync product to Weidian")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public R<Void> manualSync(@PathVariable @Min(1) Long id) {
    sync.manualSync(id);
    return R.ok(null);
  }

  @PostMapping("/products/{id}/sync-conflict/resolutions")
  @SaCheckPermission("product:edit")
  @AuditLog(module = "PRODUCT", action = "Resolve product sync conflict")
  public R<Void> resolve(
      @PathVariable @Min(1) Long id, @Valid @RequestBody SyncConflictResolutionRequest request) {
    sync.resolveConflict(id, request.decision());
    return R.ok(null);
  }
}
