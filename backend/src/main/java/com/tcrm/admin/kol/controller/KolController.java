package com.tcrm.admin.kol.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaCheckRole;
import com.tcrm.admin.kol.service.KolCleanupService;
import com.tcrm.admin.kol.service.KolPromotionService;
import com.tcrm.admin.kol.service.KolService;
import com.tcrm.admin.shared.AuditLog;
import com.tcrm.admin.shared.PageResult;
import com.tcrm.admin.shared.R;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * KOL management (task 04 / 25a / 29). Permission codes are checked here. A staff account with OWN
 * scope sees only KOLs assigned to them; changing the BD is super-admin only.
 */
@RestController
@RequestMapping("/admin-api/kol/kols")
public class KolController {
  private final KolService kols;
  private final KolPromotionService promotions;
  private final KolCleanupService cleanup;

  public KolController(KolService kols, KolPromotionService promotions, KolCleanupService cleanup) {
    this.kols = kols;
    this.promotions = promotions;
    this.cleanup = cleanup;
  }

  @GetMapping
  @SaCheckPermission("kol:view")
  public R<PageResult<KolVO>> list(@Valid @ModelAttribute KolQuery q) {
    return R.ok(kols.page(q.toFilter()).map(KolVO::from));
  }

  public record InviterVO(Long id, String username, String nickname) {}

  @GetMapping("/inviters")
  @SaCheckPermission("kol:view")
  public R<List<InviterVO>> inviters() {
    return R.ok(
        kols.listInviters().stream()
            .map(bd -> new InviterVO(bd.id(), bd.username(), bd.nickname()))
            .toList());
  }

  @GetMapping("/{id}")
  @SaCheckPermission("kol:view")
  public R<KolDetailVO> get(@PathVariable @Min(1) Long id) {
    return R.ok(KolDetailVO.from(kols.get(id)));
  }

  @PostMapping
  @SaCheckPermission("kol:edit")
  @AuditLog(module = "KOL", action = "Create")
  public R<KolVO> create(@Valid @RequestBody CreateKolRequest r) {
    return R.ok(KolVO.from(kols.create(r.toCommand())));
  }

  @PutMapping("/{id}")
  @SaCheckPermission("kol:edit")
  @AuditLog(module = "KOL", action = "Edit")
  public R<Void> edit(@PathVariable @Min(1) Long id, @Valid @RequestBody EditKolRequest r) {
    kols.update(id, r.toCommand());
    return R.ok(null);
  }

  @PutMapping("/{id}/status")
  @SaCheckPermission("kol:edit")
  @AuditLog(module = "KOL", action = "Change status")
  public R<Void> status(@PathVariable @Min(1) Long id, @Valid @RequestBody KolStatusRequest r) {
    kols.updateStatus(id, r.status());
    return R.ok(null);
  }

  /** Super administrator only. The service still rejects a staff account with OWN scope. */
  @PutMapping("/{id}/bd-user")
  @SaCheckRole("SUPER_ADMIN")
  @AuditLog(module = "KOL", action = "Change BD")
  public R<Void> bdUser(@PathVariable @Min(1) Long id, @Valid @RequestBody ChangeBdUserRequest r) {
    kols.updateBdUser(id, r.bdUserId());
    return R.ok(null);
  }

  /**
   * Super administrator only (task 147): replaces the password with a generated one that is
   * returned once, kills every session of the KOL and invalidates unused self-service reset links.
   */
  @PostMapping("/{id}/password-reset")
  @SaCheckRole("SUPER_ADMIN")
  @AuditLog(module = "KOL", action = "Reset password")
  public R<ResetKolPasswordVO> resetPassword(@PathVariable @Min(1) Long id) {
    return R.ok(new ResetKolPasswordVO(kols.adminResetPassword(id)));
  }

  /** Same permission as editing a KOL (task 12a §4.3); 409 when already activated. */
  @PostMapping("/{id}/invite")
  @SaCheckPermission("kol:edit")
  @AuditLog(module = "KOL", action = "Resend invite")
  public R<Void> invite(@PathVariable @Min(1) Long id) {
    kols.resendInvite(id);
    return R.ok(null);
  }

  @PostMapping("/{id}/review")
  @SaCheckPermission("kol:edit")
  @AuditLog(module = "KOL", action = "Review KOL")
  public R<Void> review(@PathVariable @Min(1) Long id, @Valid @RequestBody ReviewKolRequest r) {
    promotions.review(id, r.toCommand());
    return R.ok(null);
  }

  @GetMapping("/{id}/promotion-config")
  @SaCheckPermission("kol:view")
  public R<PromotionConfigVO> promotionConfig(@PathVariable @Min(1) Long id) {
    return R.ok(PromotionConfigVO.from(promotions.getConfig(id)));
  }

  @PutMapping("/{id}/promotion-config")
  @SaCheckPermission("kol:edit")
  @AuditLog(module = "KOL", action = "Save promotion config")
  public R<Void> savePromotionConfig(
      @PathVariable @Min(1) Long id, @Valid @RequestBody PromotionConfigRequest r) {
    promotions.updateConfig(id, r.toCommand());
    return R.ok(null);
  }

  @GetMapping("/{id}/promotion-records")
  @SaCheckPermission("kol:view")
  public R<PageResult<PromotionRecordVO>> promotionRecords(
      @PathVariable @Min(1) Long id,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
      @RequestParam(defaultValue = "false") boolean rateOnly) {
    return R.ok(promotions.pageRecords(id, page, size, rateOnly).map(PromotionRecordVO::from));
  }

  @PutMapping("/{id}/auto-cleanup")
  @SaCheckPermission("kol:edit")
  public R<Void> autoCleanup(
      @PathVariable @Min(1) Long id, @Valid @RequestBody AutoCleanupRequest r) {
    cleanup.setAutoCleanupDays(id, r.days());
    return R.ok(null);
  }

  public record AutoCleanupRequest(@Min(1) @jakarta.validation.constraints.Max(365) Integer days) {}
}
