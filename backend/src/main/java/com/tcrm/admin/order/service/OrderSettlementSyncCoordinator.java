package com.tcrm.admin.order.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tcrm.admin.integration.api.WeidianAuthorizationApi;
import com.tcrm.admin.order.mapper.OrderSyncStateMapper;
import com.tcrm.admin.order.model.OrderSyncStateDO;
import com.tcrm.admin.order.service.SettlementPullPlanner.Action;
import com.tcrm.admin.product.api.ShopAccessApi;
import com.tcrm.admin.shared.DistributedLocks;
import com.tcrm.admin.shared.TenantScope;
import com.tcrm.admin.shared.api.SystemConfigApi;
import com.tcrm.admin.system.api.EnabledTenantApi;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Fixed-cadence settlement flow pull (task 76 §3.4). Every five minutes each enabled company's
 * authorized shops are checked against the platform system configuration: the incremental interval
 * ({@code weidian.settlement.sync-interval-minutes}) and the daily Beijing backfill hour ({@code
 * weidian.settlement.backfill-hour}) are read each round, so configuration changes apply without a
 * restart. Per-shop non-waiting watchdog locks prevent double execution; pull failures only log and
 * retry on the next round without touching the order sync. A commission recompute that fails for a
 * single order does not hold the shop back (task 91, L-023): that order carries a retry mark and
 * only it is retried, while the checkpoints advance.
 */
@Service
public class OrderSettlementSyncCoordinator {
  private static final Logger LOG = LoggerFactory.getLogger(OrderSettlementSyncCoordinator.class);

  /** Config keys of SystemConfigDefinition; read each round so changes apply without restart. */
  private static final String KEY_SYNC_INTERVAL_MINUTES =
      "weidian.settlement.sync-interval-minutes";

  private static final String KEY_BACKFILL_HOUR = "weidian.settlement.backfill-hour";

  private final OrderSettlementFlowService flows;
  private final DistributedLocks locks;
  private final EnabledTenantApi tenants;
  private final ShopAccessApi shops;
  private final WeidianAuthorizationApi authorization;
  private final OrderSyncStateMapper states;
  private final SystemConfigApi config;
  private final Clock clock;

  @Autowired
  public OrderSettlementSyncCoordinator(
      OrderSettlementFlowService flows,
      DistributedLocks locks,
      EnabledTenantApi tenants,
      ShopAccessApi shops,
      WeidianAuthorizationApi authorization,
      OrderSyncStateMapper states,
      SystemConfigApi config) {
    this(flows, locks, tenants, shops, authorization, states, config, Clock.systemUTC());
  }

  OrderSettlementSyncCoordinator(
      OrderSettlementFlowService flows,
      DistributedLocks locks,
      EnabledTenantApi tenants,
      ShopAccessApi shops,
      WeidianAuthorizationApi authorization,
      OrderSyncStateMapper states,
      SystemConfigApi config,
      Clock clock) {
    this.flows = flows;
    this.locks = locks;
    this.tenants = tenants;
    this.shops = shops;
    this.authorization = authorization;
    this.states = states;
    this.config = config;
    this.clock = clock;
  }

  @Scheduled(cron = "0 */5 * * * *", zone = "UTC")
  public void scheduled() {
    TenantScope.runSystem(
        "enumerate enabled companies for settlement flow pull",
        () -> {
          for (Long tenantId : tenants.enabledTenantIds()) {
            try {
              TenantScope.runCompany(tenantId, this::company);
            } catch (RuntimeException error) {
              LOG.error("Settlement flow pull failed for company {}", tenantId, error);
            }
          }
        });
  }

  private void company() {
    var authorized = authorization.authorizedShopIds();
    for (var shop : shops.listShops()) {
      if (!shop.includesSales()
          || !Integer.valueOf(1).equals(shop.status())
          || !authorized.contains(shop.id())) {
        continue;
      }
      try {
        locks.run("weidian:settlement:" + shop.id(), 0, -1, () -> pullIfDue(shop.id()));
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        return;
      } catch (RuntimeException error) {
        LOG.error("Settlement flow pull failed for shop {}", shop.id(), error);
      }
    }
  }

  /**
   * Pulls whichever action the shop is due for and advances the persisted checkpoints — but only
   * when the pull succeeded (review rework, task 76): a failed Weidian pull leaves the checkpoints
   * in place, and the next round recovers the recompute set from the persisted flows. Since task 91
   * (L-023) a failed recompute of one order is recorded on that order and no longer counts against
   * the pull, so the checkpoints advance; only a failure that could not be recorded keeps them.
   */
  void pullIfDue(long shopId) {
    Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
    OrderSyncStateDO state = findState(shopId);
    Instant lastPull = state == null ? null : state.getSettlementPullAt();
    Instant lastBackfill = state == null ? null : state.getSettlementBackfillAt();
    Action action =
        SettlementPullPlanner.decide(
            now,
            config.getInt(KEY_SYNC_INTERVAL_MINUTES),
            config.getInt(KEY_BACKFILL_HOUR),
            lastPull,
            lastBackfill);
    if (action == Action.NONE) {
      return;
    }
    boolean ok;
    if (action == Action.BACKFILL) {
      // The backfill covers the incremental window, so it also counts as this round's pull.
      ok = flows.pull(shopId, now.minus(SettlementPullPlanner.BACKFILL_LOOKBACK), now, lastPull);
      if (ok) {
        stamp(shopId, now, now);
      }
    } else {
      ok = flows.pull(shopId, now.minus(SettlementPullPlanner.INCREMENTAL_LOOKBACK), now, lastPull);
      if (ok) {
        stamp(shopId, null, now);
      }
    }
    if (!ok) {
      LOG.warn("settlement flow pull incomplete for shop {}: checkpoints stay for retry", shopId);
    }
  }

  private OrderSyncStateDO findState(long shopId) {
    return states.selectOne(
        new LambdaQueryWrapper<OrderSyncStateDO>().eq(OrderSyncStateDO::getShopId, shopId));
  }

  /** Persists the checkpoints of a successful pull; a failed pull keeps them for the retry. */
  private void stamp(long shopId, Instant backfillAt, Instant pullAt) {
    OrderSyncStateDO state = findState(shopId);
    boolean create = state == null;
    if (create) {
      state = new OrderSyncStateDO();
      state.setShopId(shopId);
    }
    if (backfillAt != null) {
      state.setSettlementBackfillAt(backfillAt);
    }
    if (pullAt != null) {
      state.setSettlementPullAt(pullAt);
    }
    if (create) {
      states.insert(state);
    } else {
      states.updateById(state);
    }
  }
}
