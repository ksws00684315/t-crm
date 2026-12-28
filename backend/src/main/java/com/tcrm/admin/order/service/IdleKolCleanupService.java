package com.tcrm.admin.order.service;

import com.tcrm.admin.kol.api.KolCleanupApi;
import com.tcrm.admin.kol.api.KolCleanupApi.CleanupKolSnapshot;
import com.tcrm.admin.kol.api.PromotingKolDTO;
import com.tcrm.admin.order.mapper.OrderMapper;
import com.tcrm.admin.product.api.KolCleanupItemApi;
import com.tcrm.admin.product.api.KolItemApi;
import com.tcrm.admin.product.api.KolMappingsChangedEvent;
import com.tcrm.admin.security.api.AccountDTO;
import com.tcrm.admin.security.api.CurrentUserContext;
import com.tcrm.admin.security.api.Role;
import com.tcrm.admin.shared.AuditSanitizer;
import com.tcrm.admin.shared.BusinessException;
import com.tcrm.admin.shared.ErrorCode;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.shared.TransactionalEvents;
import com.tcrm.admin.shared.api.UnreleasedCommissionApi;
import com.tcrm.admin.system.api.ExternalAuditApi;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Idle-KOL cleanup orchestration (task 25a / 29 / 33): order owns the scheduled and manual job so
 * pay-time and Weidian deletes go through api packages.
 */
@Service
public class IdleKolCleanupService {
  private static final Logger LOG = LoggerFactory.getLogger(IdleKolCleanupService.class);
  private final KolCleanupApi cleanup;
  private final KolItemApi items;
  private final KolCleanupItemApi cleanupItems;
  private final UnreleasedCommissionApi positions;
  private final OrderMapper orders;
  private final CurrentUserContext current;
  private final ExternalAuditApi audit;
  private final AuditSanitizer sanitizer;
  private final TransactionTemplate tx;
  private final ApplicationEventPublisher events;

  public IdleKolCleanupService(
      KolCleanupApi cleanup,
      KolItemApi items,
      KolCleanupItemApi cleanupItems,
      UnreleasedCommissionApi positions,
      OrderMapper orders,
      CurrentUserContext current,
      ExternalAuditApi audit,
      AuditSanitizer sanitizer,
      ApplicationEventPublisher events,
      TransactionTemplate tx) {
    this.events = events;
    this.cleanup = cleanup;
    this.items = items;
    this.cleanupItems = cleanupItems;
    this.positions = positions;
    this.orders = orders;
    this.current = current;
    this.audit = audit;
    this.sanitizer = sanitizer;
    this.tx = tx;
  }

  /** Runs for the current company; each KOL supplies its own idle threshold. */
  public int executeForCurrentTenant() {
    Instant now = Instant.now();
    List<IdleKol> idle = findIdle(now);
    int cleaned = 0;
    for (IdleKol candidate : idle) {
      if (cleanOne(candidate, now, "AUTO", null, null)) {
        cleaned++;
      }
    }
    if (cleaned > 0) {
      Long tenant = TenantScope.companyId();
      audit.recordTenantWriteOperation(
          tenant == null ? 0L : tenant,
          0L,
          "KOL",
          "Idle KOL cleanup",
          "SYSTEM",
          "/internal/kol/cleanup",
          sanitizer.sanitize(Map.of("cleaned", cleaned)));
    }
    return cleaned;
  }

  /**
   * Days until the same idle threshold used by the scheduled cleanup, scoped to visible KOLs. Only
   * KOLs with current mappings ({@code valid_to IS NULL}) are present in the returned map; a KOL
   * with no current mapping is omitted rather than reported as 0 or full days (ADR-043).
   */
  public Map<Long, Integer> remainingDays(List<Long> ids) {
    if (ids == null || ids.isEmpty() || ids.size() > 100) {
      return Map.of();
    }
    AccountDTO user = current.user();
    Set<Long> wanted = Set.copyOf(ids);
    // The ids-scoped query keeps promotion-record lookups proportional to the current page
    // instead of every promoting KOL of the company.
    List<PromotingKolDTO> promoting =
        cleanup.listPromotingWithLastPromotingAt(wanted).stream()
            .filter(kol -> !user.ownScope() || user.id().equals(kol.bdUserId()))
            .toList();
    List<Long> promotingIds = promoting.stream().map(PromotingKolDTO::id).toList();
    Map<Long, Instant> lastPay = lastPayByKol(promotingIds);
    Map<Long, Instant> latestMapping = items.latestCurrentMappingTimeByKol(promotingIds);
    Instant now = Instant.now();
    Map<Long, Integer> result = new HashMap<>();
    for (PromotingKolDTO kol : promoting) {
      Instant latestMappingAt = latestMapping.get(kol.id());
      if (latestMappingAt == null || kol.autoCleanupDays() == null) {
        continue;
      }
      Instant idleSince = idleSince(lastPay.get(kol.id()), kol, latestMappingAt);
      long seconds =
          Duration.between(now, idleSince.plus(kol.autoCleanupDays(), ChronoUnit.DAYS))
              .getSeconds();
      result.put(kol.id(), (int) Math.max(0, (seconds + 86_399) / 86_400));
    }
    return result;
  }

  /** Separate explicit account operation. Never schedules a Weidian deletion. */
  public void deleteCreator(long kolId, String code) {
    if (current.user().role() != Role.SUPER_ADMIN) {
      throw new BusinessException(ErrorCode.AUTH_FORBIDDEN);
    }
    tx.executeWithoutResult(
        status -> {
          CleanupKolSnapshot snap =
              cleanup
                  .lockKol(kolId)
                  .orElseThrow(() -> new BusinessException(ErrorCode.COMMON_NOT_FOUND));
          if (!snap.kolCode().equals(code)) {
            throw new BusinessException(ErrorCode.KOL_DELETE_CODE_MISMATCH);
          }
          if (positions.hasUnreleasedCommission(kolId)) {
            throw new BusinessException(ErrorCode.KOL_CLEANUP_COMMISSION_UNRELEASED);
          }
          if (positions.hasInFlightFunds(kolId)) {
            throw new BusinessException(ErrorCode.KOL_DELETE_IN_FLIGHT_FUNDS);
          }
          if (items.hasOpenMappings(kolId)) {
            throw new BusinessException(ErrorCode.KOL_DELETE_ACTIVE_LINKS);
          }
          if (!cleanup.softDeleteLockedKol(kolId)) {
            throw new BusinessException(ErrorCode.COMMON_NOT_FOUND);
          }
        });
  }

  /** Manual cleanup for one KOL (task 29). Same effect as auto; reason required. */
  public void cleanupManual(long kolId, String reason) {
    AccountDTO user = current.user();
    String cleanedReason = requireReason(reason);
    Instant now = Instant.now();
    tx.executeWithoutResult(
        status -> {
          Optional<CleanupKolSnapshot> locked = cleanup.lockKol(kolId);
          if (locked.isEmpty()) {
            throw new BusinessException(ErrorCode.COMMON_NOT_FOUND);
          }
          CleanupKolSnapshot snap = locked.get();
          if (user.ownScope() && !user.id().equals(snap.bdUserId())) {
            throw new BusinessException(ErrorCode.AUTH_FORBIDDEN);
          }
          if (positions.hasUnreleasedCommission(kolId)) {
            throw new BusinessException(ErrorCode.KOL_CLEANUP_COMMISSION_UNRELEASED);
          }
          cleanupItems.createPendingItems(
              snap.id(), snap.kolCode(), snap.bdUserId(), "MANUAL", cleanedReason, now, user.id());
          if (!closeLinks(snap.id(), now, user.id())) {
            // Roll back the pending detail rows inserted above so a 0-close never leaves orphans.
            throw new BusinessException(ErrorCode.KOL_CLEANUP_NO_LINKS);
          }
        });
    cleanupItems.enqueueDeletesForKol(kolId);
    audit.recordTenantWriteOperation(
        user.tenantId(),
        user.id(),
        "KOL",
        "Manual KOL cleanup",
        "POST",
        "/admin-api/kol/kols/" + kolId + "/cleanup",
        sanitizer.sanitize(Map.of("kolId", kolId)));
  }

  /** Package-visible for unit tests: same per-KOL idle rule as scheduled execution. */
  List<IdleKol> findIdle(Instant now) {
    List<PromotingKolDTO> promoting = cleanup.listPromotingWithLastPromotingAt();
    List<Long> promotingIds = promoting.stream().map(PromotingKolDTO::id).toList();
    Map<Long, Instant> lastPay = lastPayByKol(promotingIds);
    Map<Long, Instant> latestMapping = items.latestCurrentMappingTimeByKol(promotingIds);
    List<IdleKol> out = new ArrayList<>();
    for (PromotingKolDTO kol : promoting) {
      Instant latestMappingAt = latestMapping.get(kol.id());
      if (latestMappingAt == null || kol.autoCleanupDays() == null) {
        continue;
      }
      Instant cutoff = now.minus(kol.autoCleanupDays(), ChronoUnit.DAYS);
      Instant lastOrder = lastPay.get(kol.id());
      Instant idleSince = idleSince(lastOrder, kol, latestMappingAt);
      if (idleSince.isBefore(cutoff)) {
        out.add(
            new IdleKol(kol.id(), kol.kolCode(), kol.name(), kol.bdUserId(), lastOrder, idleSince));
      }
    }
    return out;
  }

  private boolean cleanOne(
      IdleKol candidate, Instant now, String trigger, String reason, Long actorId) {
    Long kolId = candidate.id();
    Boolean closed;
    try {
      closed =
          tx.execute(
              status -> {
                Optional<CleanupKolSnapshot> locked = cleanup.lockPromotingKol(kolId);
                if (locked.isEmpty()) {
                  return false;
                }
                CleanupKolSnapshot snap = locked.get();
                Integer days = snap.autoCleanupDays();
                if (days == null) {
                  return false;
                }
                List<PromotingKolDTO> fresh =
                    cleanup.listPromotingWithLastPromotingAt(List.of(kolId));
                if (fresh.isEmpty()) {
                  return false;
                }
                Map<Long, Instant> latestMap = items.latestCurrentMappingTimeByKol(List.of(kolId));
                Instant latestMappingAt = latestMap.get(kolId);
                if (latestMappingAt == null) {
                  return false;
                }
                Instant lastOrder = lastPayByKol(List.of(kolId)).get(kolId);
                Instant idleSince = idleSince(lastOrder, fresh.get(0), latestMappingAt);
                Instant cutoff = now.minus(days, ChronoUnit.DAYS);
                if (!idleSince.isBefore(cutoff)) {
                  return false;
                }
                if (positions.hasUnreleasedCommission(kolId)) {
                  LOG.info("idle cleanup skipped: KOL {} still has unreleased commission", kolId);
                  return false;
                }
                cleanupItems.createPendingItems(
                    snap.id(), snap.kolCode(), snap.bdUserId(), trigger, reason, now, actorId);
                if (!closeLinks(kolId, now, actorId)) {
                  throw new BusinessException(ErrorCode.KOL_CLEANUP_NO_LINKS);
                }
                return true;
              });
    } catch (BusinessException e) {
      if (e.getErrorCode() == ErrorCode.KOL_CLEANUP_NO_LINKS) {
        return false;
      }
      throw e;
    }
    if (Boolean.TRUE.equals(closed)) {
      cleanupItems.enqueueDeletesForKol(kolId);
      return true;
    }
    return false;
  }

  /**
   * Idle baseline (ADR-043): the first non-null of {@code lastOrderAt}, {@code lastPromotingAt},
   * {@code fallbackIdleAt}, then later of that base and {@code latestMappingAt}; a newer mapping
   * only delays cleanup.
   */
  private static Instant idleSince(
      Instant lastOrderAt, PromotingKolDTO kol, Instant latestMappingAt) {
    Instant base = lastOrderAt != null ? lastOrderAt : kol.lastPromotingAt();
    if (base == null) {
      base = kol.fallbackIdleAt();
    }
    if (base == null || base.isBefore(latestMappingAt)) {
      return latestMappingAt;
    }
    return base;
  }

  private boolean closeLinks(Long kolId, Instant now, Long actorId) {
    if (items.closeCurrentMappingsForKol(kolId, now, actorId) == 0) {
      return false;
    }
    TransactionalEvents.publish(events, new KolMappingsChangedEvent(kolId));
    return true;
  }

  private Map<Long, Instant> lastPayByKol(List<Long> kolIds) {
    Map<Long, Instant> out = new HashMap<>();
    if (kolIds == null || kolIds.isEmpty()) {
      return out;
    }
    for (OrderMapper.KolLastPayRow row : orders.lastAttributedPayTimes(kolIds)) {
      if (row.getKolId() != null && row.getPayTime() != null) {
        out.put(row.getKolId(), row.getPayTime());
      }
    }
    return out;
  }

  private static String requireReason(String reason) {
    if (reason == null || reason.isBlank()) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED);
    }
    String value = reason.strip();
    if (value.length() > 200) {
      throw new BusinessException(ErrorCode.COMMON_VALIDATION_FAILED);
    }
    return value;
  }

  record IdleKol(
      Long id,
      String kolCode,
      String name,
      Long bdUserId,
      Instant lastOrderAt,
      Instant idleSince) {}
}
