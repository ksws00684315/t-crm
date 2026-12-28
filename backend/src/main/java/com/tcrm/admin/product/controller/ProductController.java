package com.tcrm.admin.product.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.tcrm.admin.product.api.ProductInventoryApi;
import com.tcrm.admin.product.model.ProductChildRow;
import com.tcrm.admin.product.service.ProductService;
import com.tcrm.admin.product.service.ProductSyncService;
import com.tcrm.admin.shared.AuditLog;
import com.tcrm.admin.shared.PageResult;
import com.tcrm.admin.shared.R;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Original products (task 05 §4.2, §5). Read, edit and status each declare their own permission
 * code. Editing, on/off sale and refreshing from Weidian (ADR-041 §4, §7) also create the sync task
 * that pushes the values back to Weidian.
 */
@RestController
@RequestMapping("/admin-api/product/products")
public class ProductController {
  private final ProductService products;
  private final ProductSyncService sync;

  public ProductController(ProductService products, ProductSyncService sync) {
    this.products = products;
    this.sync = sync;
  }

  @PostMapping
  @SaCheckPermission("product:edit")
  @AuditLog(module = "PRODUCT", action = "Add source product from Weidian")
  public R<Long> add(@Valid @RequestBody AddSourceProductRequest request) {
    return R.ok(sync.addSource(request.shopId(), request.itemId()));
  }

  @GetMapping
  @SaCheckPermission("product:view")
  public R<PageResult<ProductVO>> list(@Valid @ModelAttribute ProductQuery q) {
    var page = products.page(q.toFilter());
    var counts = products.childCounts(page.items());
    var times = products.adjustmentTimes(page.items());
    return R.ok(
        page.map(p -> ProductVO.from(p, counts.getOrDefault(p.id(), 0), times.get(p.id()))));
  }

  @GetMapping("/{id}/children")
  @SaCheckPermission("product:view")
  public R<java.util.List<ProductChildRow>> children(@PathVariable @Min(1) Long id) {
    return R.ok(products.children(id));
  }

  @GetMapping("/pending-mothers")
  @SaCheckPermission("product:edit")
  public R<java.util.List<ProductService.PendingMother>> pendingMothers() {
    return R.ok(products.pendingMothers());
  }

  @GetMapping("/refresh-targets")
  @SaCheckPermission("product:edit")
  public R<java.util.List<Long>> refreshTargets() {
    return R.ok(products.refreshTargets());
  }

  @GetMapping("/{id}")
  @SaCheckPermission("product:view")
  public R<ProductDetailVO> get(@PathVariable @Min(1) Long id) {
    return R.ok(ProductDetailVO.from(products.get(id)));
  }

  @GetMapping("/{id}/inventory")
  @SaCheckPermission("product:view")
  public R<ProductInventoryApi.Inventory> inventory(@PathVariable @Min(1) Long id) {
    return R.ok(products.inventory(id));
  }

  @GetMapping("/{id}/detail-blocks")
  @SaCheckPermission("product:view")
  public R<java.util.List<ProductInventoryApi.DetailBlock>> detailBlocks(
      @PathVariable @Min(1) Long id) {
    return R.ok(products.detailBlocks(id));
  }

  @PutMapping("/{id}")
  @SaCheckPermission("product:edit")
  @AuditLog(module = "PRODUCT", action = "Edit product")
  public R<Void> edit(@PathVariable @Min(1) Long id, @Valid @RequestBody EditProductRequest r) {
    sync.edit(id, r.toCommand());
    return R.ok(null);
  }

  @PatchMapping("/{id}")
  @SaCheckPermission("product:edit")
  @AuditLog(module = "PRODUCT", action = "Edit product presentation")
  public R<Void> editPresentation(
      @PathVariable @Min(1) Long id, @Valid @RequestBody EditProductPresentationRequest request) {
    if (Boolean.TRUE.equals(request.titleOnly())) {
      products.updateTitle(id, request.name());
    } else {
      products.updatePresentation(id, request.name(), request.imageUrl());
    }
    return R.ok(null);
  }

  @PutMapping("/{id}/status")
  @SaCheckPermission("product:status")
  @AuditLog(module = "PRODUCT", action = "Change product status")
  public R<Void> status(@PathVariable @Min(1) Long id, @Valid @RequestBody ProductStatusRequest r) {
    sync.updateStatus(id, r.status());
    return R.ok(null);
  }

  @PostMapping("/{id}/remote-refreshes")
  @SaCheckPermission("product:edit")
  @AuditLog(module = "PRODUCT", action = "Refresh product from Weidian")
  public R<ProductDetailVO> refresh(@PathVariable @Min(1) Long id) {
    return R.ok(ProductDetailVO.from(sync.refresh(id)));
  }
}
