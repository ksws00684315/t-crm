package com.tcrm.admin.integration.service;

import com.tcrm.admin.integration.api.WeidianBusinessApi.AttributeGroup;
import com.tcrm.admin.integration.api.WeidianBusinessApi.AttributeValue;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemImage;
import com.tcrm.admin.integration.api.WeidianBusinessApi.ItemSku;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * Reads the item fields shared by copy (task 17b) and source-product sync (task 166) from a {@code
 * vdian.item.get} result. Package-private on purpose: the raw Weidian JSON never leaves the {@code
 * integration} module.
 */
final class WeidianItemFields {
  private WeidianItemFields() {}

  /**
   * One read SKU, including its id and the non-synchronised fields the update request must echo.
   *
   * @param skuId Weidian SKU id; null when the response had no id
   * @param attributeIds attribute value ids of the combination; null when unreadable
   * @param price SKU price; null when unreadable
   * @param stock SKU stock; null when unreadable
   * @param costPrice SKU cost price; null when unreadable
   * @param minPrice SKU minimum price; null when unreadable
   * @param maxPrice SKU maximum price; null when unreadable
   * @param image SKU image address; null when unreadable
   * @param merchantCode SKU merchant code; null when unreadable
   */
  record ParsedSku(
      Long skuId,
      List<Long> attributeIds,
      BigDecimal price,
      Integer stock,
      BigDecimal costPrice,
      BigDecimal minPrice,
      BigDecimal maxPrice,
      String image,
      String merchantCode) {}

  /** Weidian image addresses come as http://; product images must be https (task 131). */
  static String httpsUrl(String url) {
    return url.startsWith("http://") ? "https://" + url.substring("http://".length()) : url;
  }

  static List<ItemImage> images(JsonNode raw) {
    if (raw == null) {
      return List.of();
    }
    JsonNode node = raw.get("imgs");
    if (node == null || !node.isArray()) {
      node = raw.get("images");
    }
    if (node == null || !node.isArray()) {
      return List.of();
    }
    List<ItemImage> out = new ArrayList<>();
    for (JsonNode img : node) {
      String url = text(img, "url");
      if (url == null) {
        url = img.isTextual() ? img.asText() : null;
      }
      if (url != null && !url.isBlank()) {
        out.add(new ItemImage(text(img, "title"), url));
      }
    }
    return out;
  }

  static List<ItemSku> skus(JsonNode raw) {
    List<ItemSku> out = new ArrayList<>();
    for (ParsedSku sku : skuDetails(raw)) {
      out.add(
          new ItemSku(
              sku.attributeIds(),
              sku.costPrice(),
              // Same rule as the item-level code: the source SKU's merchant code would already
              // exist in the shop (task 127).
              null,
              sku.price(),
              sku.minPrice(),
              sku.maxPrice(),
              sku.stock()));
    }
    return out;
  }

  static List<ParsedSku> skuDetails(JsonNode raw) {
    if (raw == null) {
      return List.of();
    }
    JsonNode node = raw.get("skus");
    if (node == null || !node.isArray()) {
      return List.of();
    }
    List<ParsedSku> out = new ArrayList<>();
    for (JsonNode sku : node) {
      out.add(
          new ParsedSku(
              parseLong(firstText(sku, "id", "skuId", "sku_id")),
              attributeIds(sku),
              decimal(sku, "price"),
              intVal(sku, "stock"),
              decimal(sku, "costPrice"),
              decimal(sku, "minPrice"),
              decimal(sku, "maxPrice"),
              firstText(sku, "img", "image"),
              firstText(sku, "merchantCode", "sku_merchant_code")));
    }
    return out;
  }

  static List<AttributeGroup> attributes(JsonNode raw) {
    JsonNode node = raw == null ? null : raw.get("attrList");
    if (node == null || !node.isArray()) {
      return List.of();
    }
    List<AttributeGroup> out = new ArrayList<>();
    for (JsonNode group : node) {
      List<AttributeValue> values = new ArrayList<>();
      JsonNode valueNodes = group.get("attrValues");
      if (valueNodes != null && valueNodes.isArray()) {
        for (JsonNode value : valueNodes) {
          values.add(
              new AttributeValue(
                  parseLong(text(value, "attrId")), text(value, "attrValue"), text(value, "img")));
        }
      }
      out.add(new AttributeGroup(text(group, "attrTitle"), values));
    }
    return out;
  }

  /**
   * Delivery method ids Weidian returned for an item: {@code itemDeliveryDTOs[].deliveryId}, or
   * {@code item_delivery_list} entries. Empty when the item carries neither; callers decide whether
   * that blocks the operation.
   */
  static List<Integer> deliveryTypes(JsonNode raw) {
    List<Integer> out = new ArrayList<>();
    collectDeliveryTypes(raw == null ? null : raw.get("itemDeliveryDTOs"), "deliveryId", out);
    if (out.isEmpty()) {
      collectDeliveryTypes(raw == null ? null : raw.get("item_delivery_list"), null, out);
    }
    return out;
  }

  private static void collectDeliveryTypes(JsonNode node, String field, List<Integer> out) {
    if (node == null || !node.isArray()) {
      return;
    }
    for (JsonNode element : node) {
      if (field == null) {
        if (element.isIntegralNumber()) {
          out.add(element.intValue());
        } else {
          Integer parsed = parseInteger(element.asText());
          if (parsed != null) {
            out.add(parsed);
          }
        }
        continue;
      }
      Integer id = intVal(element, field);
      if (id != null) {
        out.add(id);
      }
    }
  }

  private static Integer parseInteger(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Integer.valueOf(value.strip());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** The first non-blank textual value among {@code fields}, or null. */
  static String firstText(JsonNode node, String... fields) {
    for (String field : fields) {
      String value = text(node, field);
      if (value != null) {
        return value;
      }
    }
    return null;
  }

  static String text(JsonNode node, String field) {
    if (node == null || field == null) {
      return null;
    }
    JsonNode v = node.get(field);
    if (v == null || v.isNull()) {
      return null;
    }
    String s = v.asText();
    return s == null || s.isBlank() ? null : s;
  }

  static BigDecimal decimal(JsonNode node, String field) {
    String s = text(node, field);
    if (s == null) {
      return null;
    }
    try {
      return new BigDecimal(s);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  static Integer intVal(JsonNode node, String field) {
    if (node == null) {
      return null;
    }
    JsonNode v = node.get(field);
    if (v == null || v.isNull()) {
      return null;
    }
    if (v.isIntegralNumber()) {
      return v.asInt();
    }
    try {
      return Integer.valueOf(v.asText());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  static Long parseLong(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Long.valueOf(value);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** SKU attribute ids: {@code attr_ids} joined by "-", or an array of numbers. */
  static List<Long> attributeIds(JsonNode sku) {
    JsonNode node = sku.get("attr_ids");
    if (node == null) {
      node = sku.get("attrIds");
    }
    if (node == null || node.isNull()) {
      return null;
    }
    if (node.isArray()) {
      List<Long> out = new ArrayList<>();
      for (JsonNode id : node) {
        Long parsed = id.isIntegralNumber() ? id.longValue() : parseLong(id.asText());
        if (parsed != null) {
          out.add(parsed);
        }
      }
      return out.isEmpty() ? null : out;
    }
    return attrIds(node.asText());
  }

  private static List<Long> attrIds(String joined) {
    if (joined == null) {
      return null;
    }
    List<Long> out = new ArrayList<>();
    for (String part : joined.split("-")) {
      Long id = parseLong(part.trim());
      if (id != null) {
        out.add(id);
      }
    }
    return out.isEmpty() ? null : out;
  }
}
