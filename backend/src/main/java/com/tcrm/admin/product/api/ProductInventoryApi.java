package com.tcrm.admin.product.api;

import java.util.List;

/** Read-only snapshot of the physical Weidian product. */
public interface ProductInventoryApi {
  Inventory read(long shopId, String itemId);

  record Inventory(Long stock, List<Variant> variants) {}

  record Variant(String name, String price, Integer stock, String code) {}
}
