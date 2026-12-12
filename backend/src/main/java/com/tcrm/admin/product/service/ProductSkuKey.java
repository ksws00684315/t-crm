package com.tcrm.admin.product.service;

import com.tcrm.admin.product.api.WeidianItemSyncApi.ItemAttribute;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import tools.jackson.core.type.TypeReference;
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
  private static final TypeReference<List<ProductSkuDTO.AttrValue>> ATTR_VALUES =
      new TypeReference<>() {};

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

  /**
   * The attributes stored in one {@code crm_product_sku} row. An unreadable or empty value yields
   * an empty list, so the caller treats the model as one it cannot add to a copy instead of failing
   * the whole round on one bad row.
   */
  static List<ItemAttribute> attributes(String attrValuesJson) {
    if (attrValuesJson == null || attrValuesJson.isBlank()) {
      return List.of();
    }
    try {
      return JSON.readValue(attrValuesJson, ATTR_VALUES).stream()
          .filter(
              value ->
                  value != null
                      && value.attrTitle() != null
                      && !value.attrTitle().isBlank()
                      && value.attrValue() != null
                      && !value.attrValue().isBlank())
          .map(value -> new ItemAttribute(value.attrTitle(), value.attrValue()))
          .toList();
    } catch (RuntimeException e) {
      return List.of();
    }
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
