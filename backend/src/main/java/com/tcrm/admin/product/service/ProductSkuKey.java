package com.tcrm.admin.product.service;

import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;

/**
 * Key and storage format of one SKU combination (design §5.2): the key is every {@code name:value}
 * pair sorted by attribute name and joined with {@code ;}, so the same combination yields the same
 * key whatever order Weidian returns the attributes in.
 */
final class ProductSkuKey {
  /** {@code crm_product_sku.attr_key} length; a longer combination cannot be stored. */
  static final int MAX_LENGTH = 200;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private ProductSkuKey() {}

  /** Empty when no attribute has both a name and a value. */
  static String of(List<ItemAttribute> attributes) {
    return usable(attributes).stream()
        .sorted(Comparator.comparing(ItemAttribute::name))
        .map(attribute -> attribute.name() + ":" + attribute.value())
        .collect(Collectors.joining(";"));
  }

  /** The combination in Weidian's attribute order. */
  static List<ProductSkuDTO.AttrValue> attrValues(List<ItemAttribute> attributes) {
    return usable(attributes).stream()
        .map(attribute -> new ProductSkuDTO.AttrValue(attribute.name(), attribute.value()))
        .toList();
  }

  /** {@code [{"attrTitle":"颜色","attrValue":"黑色"}]}, in Weidian's attribute order. */
  static String attrValuesJson(List<ItemAttribute> attributes) {
    return JSON.writeValueAsString(attrValues(attributes));
  }

  private static List<ItemAttribute> usable(List<ItemAttribute> attributes) {
    if (attributes == null) {
      return List.of();
    }
    return attributes.stream()
        .filter(
            attribute ->
                attribute != null
                    && attribute.name() != null
                    && !attribute.name().isBlank()
                    && attribute.value() != null)
        .toList();
  }
}
