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
   * {@code null} when no shop has it.
   *
   * <p>Runs in system scope on purpose: the Weidian push endpoint is public, so no company context
   * exists before this lookup, while {@code crm_shop.weidian_shop_id} is unique across all
   * companies (standard 06 §2, ADR-041 §5). The company is therefore derived from the shop, not the
   * other way round; callers that already have a company use the tenant-scoped lookups above.
   */
  Long findTenantIdByWeidianShopId(String weidianShopId);
}
