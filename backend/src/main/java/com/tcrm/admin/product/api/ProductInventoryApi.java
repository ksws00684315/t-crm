package com.tcrm.admin.product.api;

import java.util.List;

/** Read-only snapshot of the physical Weidian product. */
public interface ProductInventoryApi {
  Inventory read(long shopId, String itemId);

  List<DetailBlock> detail(long shopId, String itemId);

  record Inventory(
      Long stock,
      List<Variant> variants,
      List<String> categories,
      List<String> images,
      String categoryPath) {}

  record DetailBlock(String text, String imageUrl) {}

  record Variant(
      String name,
      String price,
      Integer stock,
      String code,
      List<String> options,
      String imageUrl) {}
}
