package com.tcrm.admin.product.api;

import java.util.List;

/** Shop lookup exposed to modules that need to bind an external integration to a CRM shop. */
public interface ShopAccessApi {
  /**
   * Returns a shop in the caller's current tenant scope, or {@code null} when it is not visible.
   */
  ShopAccessDTO findShop(Long shopId);

  /**
   * Returns an enabled shop by Weidian shop id in the caller's current tenant scope, or {@code
   * null} when it is absent or disabled.
   */
  ShopAccessDTO findEnabledByWeidianShopId(String weidianShopId);

  /** Lists non-deleted shops visible to the caller's current tenant scope. */
  List<ShopAccessDTO> listShops();

  /**
   * Returns the company of the non-deleted shop with this Weidian shop id, enabled or disabled, or
   * {@code null} when no shop has it. Runs in system scope on purpose: the public Weidian push
   * endpoint has no company context before this lookup (standard 06 §2, ADR-041 §5).
   */
  Long findTenantIdByWeidianShopId(String weidianShopId);
}
